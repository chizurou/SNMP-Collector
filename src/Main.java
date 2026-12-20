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
  static String filter = "";
  static boolean once, check;

  static TomlTable parse(String s) throws Exception {
    var t = Toml.parse(s.replaceFirst("^\uFEFF", ""));
    if (t.hasErrors()) throw new Exception("TOML 格式错误 " + t.errors().getFirst().position());
    return t;
  }

  static class Device {
    String id, ip, version;
    Map<String, Object> c = new HashMap<>();
    Map<String, String> cred = new HashMap<>();
    Map<String, String> metrics = new LinkedHashMap<>();
    List<Object> formats;
    int interval, port;

    String str(String key) {
      return (String) c.getOrDefault(key, "");
    }

    int num(String key, long def) {
      return Math.toIntExact((Long) c.getOrDefault(key, def));
    }

    void add(TomlTable t) {
      if (t != null)
        for (String k : t.keySet()) {
          String oid = t.getString(List.of(k)).replaceFirst("^\\.", "");
          if (!oid.matches("[012](\\.\\d+)+")) throw new IllegalArgumentException("OID " + k);
          metrics.put(k, oid);
        }
    }

    Device(String name, TomlTable base, TomlTable local, TomlTable pool) throws Exception {
      id = name;
      c.put("by", "name_ip");
      c.put("timestamp", true);
      c.putAll(base.toMap());
      c.putAll(local.toMap());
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
      if ((boolean) c.getOrDefault("inherit_oids", true)) add(base.getTable("oids"));
      add(local.getTable("oids"));
      if (metrics.isEmpty()) throw new Exception("缺少 OID");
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
        for (String oid : ids) {
          PDU p = v3 ? new ScopedPDU() : new PDU();
          p.setType(PDU.GET);
          p.add(new VariableBinding(new OID(oid)));
          var event = snmp.send(p, target);
          var r = event.getResponse();
          if (r == null
              || r.getType() != PDU.RESPONSE
              || r.getErrorStatus() != 0
              || r.size() != 1
              || !r.get(0).getOid().equals(new OID(oid)))
            throw new Exception(
                "请求失败 "
                    + oid
                    + " "
                    + (r == null
                        ? "超时或认证失败"
                        : r.getType() == PDU.REPORT ? "v3 REPORT" : r.getErrorStatusText()));
          var b = r.get(0);
          var v = b.getVariable();
          vals.put(
              oid,
              b.isException()
                  ? null
                  : v instanceof TimeTicks tt
                      ? Long.toString(tt.getValue())
                      : v instanceof OctetString os && os.getClass() == OctetString.class
                          ? Export.decode(os.getValue())
                          : v.toString());
        }
        if (metrics.values().stream().allMatch(k -> vals.get(k) == null))
          throw new Exception("所有 OID 不可读");
        String name = str("name");
        if (name.isBlank()) name = vals.get(SYS);
        if (name == null || name.isBlank()) name = ip;
        var now = OffsetDateTime.now();
        var rows = new ArrayList<List<String>>();
        for (var m : metrics.entrySet()) {
          String value = vals.get(m.getValue());
          rows.add(
              Arrays.asList(
                  now.toString(),
                  ip,
                  str("vendor"),
                  name,
                  m.getKey(),
                  m.getValue(),
                  value == null ? "unavailable" : "OK",
                  value));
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
        Export.save(out.resolve(id), stem, formats, rows);
        var missing =
            metrics.keySet().stream().filter(k -> vals.get(metrics.get(k)) == null).toList();
        System.out.println(now + " " + id + " v" + version + " " + stem + " 不可读 " + missing);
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
        case "--out" -> out = Path.of(args[++i]);
        case "--device" -> filter = args[++i];
        case "--check" -> check = true;
        case "--once" -> once = true;
        case "--encrypt" -> encrypt = true;
        case "--help" -> {
          System.out.println("--config DIR --out DIR --device ID --once --check --encrypt");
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
