import java.nio.file.*;
import java.util.*;
import org.dhatim.fastexcel.Workbook;

class Export {
  static String decode(byte[] b) {
    try {
      return java.nio.charset.StandardCharsets.UTF_8
          .newDecoder()
          .decode(java.nio.ByteBuffer.wrap(b))
          .toString();
    } catch (Exception e) {
      return "0x" + HexFormat.of().formatHex(b);
    }
  }

  static List<String> keys =
      List.of("time", "ip", "vendor", "name", "metric", "oid", "status", "value");

  static void save(Path dir, String stem, List<Object> formats, List<List<String>> rows)
      throws Exception {
    Files.createDirectories(dir);
    var files = new LinkedHashMap<Path, Path>();
    var table = new ArrayList<List<String>>();
    table.add(keys);
    table.addAll(rows);
    try {
      for (Object fmt : formats) {
        Path f = Files.createTempFile(dir, "snmp", ".tmp");
        files.put(f, dir.resolve(stem + "." + fmt));
        switch (fmt.toString()) {
          case "xlsx" -> {
            try (var stream = Files.newOutputStream(f);
                var book = new Workbook(stream, "SNMP", "1.0")) {
              var ws = book.newWorksheet("SNMP");
              ws.freezePane(0, 1);
              for (int j = 0; j < 8; j++) {
                ws.width(j, j == 7 ? 60 : j == 0 || j == 5 ? 40 : 20);
                for (int i = 0; i < table.size(); i++) {
                  String value = table.get(i).get(j);
                  if (value != null) ws.value(i, j, value);
                }
              }
              ws.range(0, 0, 0, 7).style().bold().fillColor("BFE1EB").set();
            }
          }
          case "txt" -> {
            var text = new StringBuilder("\uFEFF");
            for (var row : table) {
              var line = new StringJoiner("\t");
              for (String v : row) {
                if (v == null) v = "";
                if (v.matches("(?s).*[\\t\\r\\n\"] .*".replace("] ", "]")))
                  v = "\"" + v.replace("\"", "\"\"") + "\"";
                line.add(v);
              }
              text.append(line).append("\r\n");
            }
            Files.writeString(f, text);
          }
          case "json" -> {
            var objects = new ArrayList<Map<String, String>>();
            for (var row : rows) {
              var obj = new LinkedHashMap<String, String>();
              for (int j = 0; j < 8; j++) obj.put(keys.get(j), row.get(j));
              objects.add(obj);
            }
            Files.writeString(
                f,
                new com.google.gson.GsonBuilder()
                    .serializeNulls()
                    .setPrettyPrinting()
                    .create()
                    .toJson(objects));
          }
        }
      }
      for (var entry : files.entrySet()) {
        try {
          Files.move(
              entry.getKey(),
              entry.getValue(),
              StandardCopyOption.ATOMIC_MOVE,
              StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException e) {
          Files.move(entry.getKey(), entry.getValue(), StandardCopyOption.REPLACE_EXISTING);
        }
      }
    } finally {
      for (var f : files.keySet()) Files.deleteIfExists(f);
    }
  }
}
