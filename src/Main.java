import java.nio.file.*;
import java.time.*;
import java.time.format.*;
import java.util.*;
import java.util.concurrent.*;
import org.snmp4j.*;
import org.snmp4j.mp.*;
import org.snmp4j.security.*;
import org.snmp4j.smi.*;
import org.snmp4j.transport.*;
import org.tomlj.*;

public class Main {
  static final String SYS = "1.3.6.1.2.1.1.5.0";
  static final Semaphore slots = new Semaphore(8, true);
  static Path out;
  static Boolean folderOverride;
  static final Map<String, String> owners = new HashMap<>();

  static void setFolder(boolean enabled) {
    if (folderOverride != null && folderOverride != enabled)
      throw new IllegalArgumentException("--flat 和 --device-dirs 不能同时使用");
    folderOverride = enabled;
  }

  static synchronized void reserve(String id, String stem, List<Object> formats) {
    String key = stem.toLowerCase(Locale.ROOT);
    for (Object fmt : formats) {
      String owner = owners.get(key + "." + fmt);
      if (owner != null && !owner.equals(id))
        throw new IllegalArgumentException(
            "输出文件冲突 " + stem + "." + fmt + " 已由 " + owner + " 使用，请调整命名或使用 --device-dirs");
    }
    for (Object fmt : formats) owners.put(key + "." + fmt, id);
  }

  static String filter = "";
  static boolean once, check;

  static TomlTable parse(String s) throws Exception {
    var t = Toml.parse(s.replaceFirst("^\uFEFF", ""));
    if (t.hasErrors()) throw new Exception("TOML 格式错误 " + t.errors().getFirst().position());
    return t;
  }

  static class Device {
    String id, ip, version;
    boolean deviceDir;
    final Set<String> hidden = new HashSet<>();
    Map<String, Object> c = new HashMap<>();
    Map<String, String> cred = new HashMap<>();
    Map<String, String> metrics = new LinkedHashMap<>();
    List<Object> formats;
    int interval, port, batch, limit;
    Map<String, String> walks = new LinkedHashMap<>();

    String str(String key) {
      return (String) c.getOrDefault(key, "");
    }

    int num(String key, long def) {
      return Math.toIntExact((Long) c.getOrDefault(key, def));
    }

    void add(Map<String, String> dest, TomlTable t) {
      if (t != null)
        for (String k : t.keySet()) {
          String oid = t.getString(List.of(k)).replaceFirst("^\\.", "");
          if (!oid.matches("[012](\\.\\d+)+")) throw new IllegalArgumentException("OID " + k);
          dest.put(k, oid);
        }
    }

    Device(String name, TomlTable base, TomlTable local, TomlTable pool) throws Exception {
      id = name;
      c.put("by", "name_ip");
      c.put("timestamp", true);
      c.putAll(base.toMap());
      c.putAll(local.toMap());
      if (!(c.getOrDefault("device_dir", true) instanceof Boolean configured))
        throw new Exception("device_dir 必须是 true 或 false");
      deviceDir = folderOverride == null ? configured : folderOverride;
      for (String field :
          List.of("time", "ip", "vendor", "name", "oid", "status", "index", "label")) {
        String key = "include_" + field;
        if (!(c.getOrDefault(key, true) instanceof Boolean enabled))
          throw new Exception(key + " 必须是 true 或 false");
        if (!enabled) hidden.add(field);
      }
      ip = str("ip");
      if (!ip.matches("[0-9.]+|[a-fA-F0-9:]*:[a-fA-F0-9:.]*")) throw new Exception("IP");
      java.net.InetAddress.getByName(ip);
      port = num("port", 161);
      interval = num("interval", 300);
      formats = ((TomlArray) c.get("formats")).toList();
      if (port < 1
          || port > 65535
          || interval < 1
          || formats.isEmpty()
          || !Set.of("json", "txt", "xlsx").containsAll(formats)
          || !Set.of("ip", "name", "name_ip").contains(str("by"))
          || !(c.get("timestamp") instanceof Boolean)) throw new Exception("检查端口、周期、格式、命名配置");
      if ((boolean) c.getOrDefault("inherit_oids", true)) {
        add(metrics, base.getTable("oids"));
        add(walks, base.getTable("walk"));
      }
      add(metrics, local.getTable("oids"));
      add(walks, local.getTable("walk"));
      if (metrics.isEmpty() && walks.isEmpty()) throw new Exception("缺少 [oids] 或 [walk]");
      batch = num("max_repetitions", 10);
      limit = num("walk_limit", 4096);
      if (batch < 0 || batch > 100 || limit < 1 || limit > 100000)
        throw new Exception("max_repetitions 0..100, walk_limit 1..100000");
      resolveCredentials(local, pool);
    }

    void resolveCredentials(TomlTable local, TomlTable pool) throws Exception {
      String group = str("credential");
      TomlTable shared = group.isBlank() ? null : pool.getTable(List.of(group));
      String sharedVersion = shared == null ? null : shared.getString("version");
      version = local.getString("version");
      if (version == null) version = sharedVersion;
      if (version == null) throw new Exception("未找到可用凭据组 [" + group + "]，请在设备文件中填写 version 和认证信息");
      if (!Set.of("2c", "3").contains(version)) throw new Exception("version 仅支持字符串 2c 或 3");

      // Do not inherit secrets across protocol versions, or from another device.
      boolean inherit = version.equals(sharedVersion);
      for (String key : List.of("user", "auth", "auth_password", "priv_password", "community")) {
        boolean relevant = version.equals("2c") == key.equals("community");
        if (!relevant && local.contains(key))
          throw new Exception("字段 " + key + " 与 version 不匹配，请检查设备协议版本");
        if (!relevant) continue;
        String value = local.getString(key);
        if (value == null && inherit) value = shared.getString(key);
        if (value == null && key.equals("auth")) value = "SHA256";
        if (value == null || value.isBlank()) throw new Exception("缺少或留空认证字段 " + key);
        if (key.endsWith("_password") && value.length() < 8)
          throw new Exception(key + " 至少需要 8 个字符");
        cred.put(key, value);
      }
      if ("3".equals(version) && !Set.of("SHA", "SHA256").contains(secret("auth")))
        throw new Exception("auth 仅支持 SHA 或 SHA256");
    }

    String secret(String k) {
      return cred.get(k);
    }

    OctetString oct(String k) {
      return new OctetString(secret(k));
    }

    boolean poll() throws Exception {
      var address = new UdpAddress(java.net.InetAddress.getByName(ip), port);
      var transport =
          new DefaultUdpTransportMapping(new UdpAddress(ip.contains(":") ? "[::]/0" : "0.0.0.0/0"));
      var dispatcher = new MessageDispatcherImpl();
      dispatcher.addMessageProcessingModel(new MPv2c());
      try (var snmp = new Snmp(dispatcher, transport)) {
        Target<UdpAddress> target;
        boolean v3 = version.equals("3");
        if (v3) {
          var usm =
              new USM(
                  SecurityProtocols.getInstance(), new OctetString(MPv3.createLocalEngineID()), 0);
          dispatcher.addMessageProcessingModel(new MPv3(usm));
          usm.addUser(
              new UsmUser(
                  oct("user"),
                  secret("auth").equals("SHA") ? AuthSHA.ID : AuthHMAC192SHA256.ID,
                  oct("auth_password"),
                  PrivAES128.ID,
                  oct("priv_password")));
          var u = new UserTarget<UdpAddress>();
          u.setSecurityName(oct("user"));
          u.setSecurityLevel(SecurityLevel.AUTH_PRIV);
          u.setVersion(SnmpConstants.version3);
          target = u;
        } else {
          target = new CommunityTarget<>(address, oct("community"));
          target.setVersion(SnmpConstants.version2c);
        }
        target.setAddress(address);
        target.setTimeout(3000);
        target.setRetries(1);
        snmp.listen();
        var vals = new LinkedHashMap<String, String>();
        var ids = new LinkedHashSet<>(metrics.values());
        if (!str("by").equals("ip") && str("name").isBlank()) ids.add(SYS);
        var client = new Walker(snmp, target, v3, batch, limit);
        for (String oid : ids) vals.put(oid, client.get(oid));
        record Item(String metric, String oid, String index) {}
        var items = new ArrayList<Item>();
        metrics.forEach((k, v) -> items.add(new Item(k, v, "")));
        var cache = new HashMap<String, Map<String, String>>();
        for (var m : walks.entrySet()) {
          String root = m.getValue();
          if (!cache.containsKey(root)) cache.put(root, client.walk(root));
          var results = cache.get(root);
          if (results.isEmpty()) items.add(new Item(m.getKey(), root, ""));
          else
            for (String oid : results.keySet()) {
              vals.put(oid, results.get(oid));
              items.add(new Item(m.getKey(), oid, oid.substring(root.length() + 1)));
            }
        }
        if (items.stream().noneMatch(i -> vals.get(i.oid()) != null))
          throw new Exception("所有 OID 不可读");
        String name = str("name");
        if (name.isBlank()) name = vals.get(SYS);
        if (name == null || name.isBlank()) name = ip;
        var now = OffsetDateTime.now();
        var rows = new ArrayList<List<String>>();
        var missing = new LinkedHashSet<String>();
        int invalid = 0;
        for (var item : items) {
          String oid = item.oid(), value = vals.get(oid), status = Walker.status(oid, value);
          if (value == null) missing.add(item.metric());
          if (status.equals("INVALID")) invalid++;
          var row =
              new ArrayList<>(
                  Arrays.asList(
                      now.toString(), ip, str("vendor"), name, item.metric(), oid, status, value));
          if (!walks.isEmpty()) {
            row.add(item.index());
            row.add(Walker.label(oid, vals));
          }
          rows.add(row);
        }
        String stem =
            (!str("by").equals("ip") ? name : ip)
                .replaceAll("[^\\p{L}\\p{N}_.-]", "_")
                .replaceAll("^[.]+|[.]+$", "");
        if (stem.isEmpty()) stem = ip.replace(':', '_');
        if (stem.matches("(?i)(con|prn|aux|nul|com\\d|lpt\\d)(\\..*)?")) stem = "_" + stem;
        if (stem.length() > 60) stem = stem.substring(0, 60);
        String safeIp = ip.replace(':', '_');
        if (str("by").equals("name_ip") && !stem.equals(safeIp)) stem += "_" + safeIp;
        if ((boolean) c.get("timestamp"))
          stem += now.format(DateTimeFormatter.ofPattern("_yyyyMMdd_HHmmss_SSSSSS"));
        if (!deviceDir && !(boolean) c.get("timestamp")) reserve(id, stem, formats);
        Export.save(deviceDir ? out.resolve(id) : out, stem, formats, rows, hidden);
        System.out.println(
            now
                + " "
                + id
                + " v"
                + version
                + " "
                + stem
                + " 共 "
                + rows.size()
                + " 行，无效值 "
                + invalid
                + "，不可读 "
                + missing);
        return missing.isEmpty();
      }
    }

    boolean work() throws Exception {
      do {
        slots.acquire();
        long start = System.nanoTime();
        boolean ok = false;
        try {
          ok = poll();
        } catch (Exception e) {
          System.err.println(id + " " + e.getMessage());
        } finally {
          slots.release();
        }
        if (once) return ok;
        long period = interval * 1000000000L;
        TimeUnit.NANOSECONDS.sleep(period - (System.nanoTime() - start) % period);
      } while (true);
    }
  }

  public static void main(String[] args) throws Exception {
    Path root = Path.of(".");
    boolean encrypt = false;
    for (int i = 0; i < args.length; i++)
      switch (args[i]) {
        case "--config" -> root = Path.of(args[++i]);
        case "--flat" -> setFolder(false);
        case "--device-dirs" -> setFolder(true);
        case "--out" -> out = Path.of(args[++i]);
        case "--device" -> filter = args[++i];
        case "--check" -> check = true;
        case "--once" -> once = true;
        case "--encrypt" -> encrypt = true;
        case "--help" -> {
          System.out.println(
              "--config DIR --out DIR [--flat | --device-dirs] --device ID --once --check"
                  + " --encrypt");
          return;
        }
        default -> throw new Exception("未知参数");
      }
    if (out == null) out = root.resolve("output");
    var pool = parse(Vault.load(root, encrypt));
    if (encrypt) return;
    var base = parse(Files.readString(root.resolve("defaults.toml")));
    var tasks = new ArrayList<Device>();
    try (var files = Files.newDirectoryStream(root.resolve("devices"), "*.toml")) {
      for (Path f : files) {
        String id = f.getFileName().toString().replaceFirst("[.]toml$", "");
        if (id.isBlank() || id.equals(".") || id.equals("..")) throw new Exception("设备文件名无效");
        if (!filter.isEmpty() && !id.equals(filter)) continue;
        try {
          var t = parse(Files.readString(f));
          if (t.getBoolean("enabled", () -> true)) tasks.add(new Device(id, base, t, pool));
        } catch (Exception e) {
          throw new Exception(f + " " + e.getMessage());
        }
      }
    }
    System.out.println("已启用 " + tasks.size() + " 台");
    if (tasks.isEmpty() && (!check || !filter.isEmpty())) throw new Exception("没有匹配的启用设备");
    if (check) return;
    SecurityProtocols.getInstance().addDefaultProtocols().addAuthenticationProtocol(new AuthSHA());
    boolean ok = true;
    try (var exec = Executors.newVirtualThreadPerTaskExecutor()) {
      var results = new ArrayList<Future<Boolean>>();
      for (var d : tasks) results.add(exec.submit(d::work));
      for (var f : results) ok &= f.get();
    }
    if (!ok) System.exit(1);
  }
}
