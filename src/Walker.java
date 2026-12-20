import java.util.*;
import org.snmp4j.*;
import org.snmp4j.smi.*;

final class Walker {
  static final String IF = "1.3.6.1.2.1.2.2.1.",
      IFX = "1.3.6.1.2.1.31.1.1.1.",
      ENTITY = "1.3.6.1.2.1.47.1.1.1.1.",
      H3C = "1.3.6.1.4.1.25506.2.6.1.1.1.1.";
  final Snmp session;
  final Target<UdpAddress> target;
  final boolean v3;
  final int limit;
  int batch;

  Walker(Snmp session, Target<UdpAddress> target, boolean v3, int batch, int limit) {
    this.session = session;
    this.target = target;
    this.v3 = v3;
    this.batch = batch;
    this.limit = limit;
  }

  static String value(VariableBinding b) {
    var v = b.getVariable();
    if (b.isException()) return null;
    if (v instanceof TimeTicks tt) return Long.toString(tt.getValue());
    if (v.getClass() == OctetString.class) return Export.decode(((OctetString) v).getValue());
    return v.toString();
  }

  PDU query(OID cursor, int type) throws Exception {
    PDU p = v3 ? new ScopedPDU() : new PDU();
    p.setType(type);
    if (type == PDU.GETBULK) {
      p.setNonRepeaters(0);
      p.setMaxRepetitions(batch);
    }
    p.add(new VariableBinding(cursor));
    var reply = session.send(p, target).getResponse();
    if (reply == null) throw new Exception("TIMEOUT " + cursor);
    if (reply.getType() == PDU.REPORT)
      throw new Exception("v3 REPORT " + (reply.size() > 0 ? reply.get(0).getOid() : ""));
    if (reply.getType() != PDU.RESPONSE) throw new Exception("ERROR 非预期响应 " + cursor);
    return reply;
  }

  String get(String oid) throws Exception {
    var key = new OID(oid);
    var r = query(key, PDU.GET);
    if (r.getErrorStatus() != 0 || r.size() != 1 || !r.get(0).getOid().equals(key))
      throw new Exception("GET " + oid + " " + r.getErrorStatusText());
    return value(r.get(0));
  }

  // Keep a strict prefix and monotonic cursor. Never publish a truncated table.
  Map<String, String> walk(String root) throws Exception {
    var data = new LinkedHashMap<String, String>();
    OID prefix = new OID(root), cursor = prefix;
    while (true) {
      var r = query(cursor, batch > 0 ? PDU.GETBULK : PDU.GETNEXT);
      if (batch > 0
          && (r.getErrorStatus() == PDU.tooBig || (r.getErrorStatus() == 0 && r.size() == 0))) {
        batch /= 2;
        continue;
      }
      if (r.getErrorStatus() != 0 || r.size() == 0)
        throw new Exception("WALK " + root + " " + r.getErrorStatusText());
      for (var b : r.getVariableBindings()) {
        OID next = b.getOid();
        if (b.isException() || !next.startsWith(prefix)) return data;
        if (next.compareTo(cursor) <= 0) throw new Exception("WALK 索引未递增 " + next);
        if (data.size() >= limit) throw new Exception("WALK 超过 walk_limit " + root);
        data.put(next.toDottedString(), value(b));
        cursor = next;
      }
    }
  }

  static String status(String oid, String raw) {
    if (raw == null) return "unavailable";
    if (oid.startsWith(H3C + "12.") && raw.equals("65535")) return "INVALID";
    return "OK";
  }

  static String label(String oid, Map<String, String> vals) {
    String idx = oid.substring(oid.lastIndexOf('.') + 1);
    String[] columns;
    if (oid.startsWith(IF) || oid.startsWith(IFX)) columns = new String[] {IFX + "1.", IF + "2."};
    else if (oid.startsWith(ENTITY) || oid.startsWith(H3C))
      columns = new String[] {ENTITY + "7.", ENTITY + "2."};
    else return "";
    for (String col : columns) {
      String name = vals.get(col + idx);
      if (name != null && !name.isBlank()) return name;
    }
    return "";
  }
}
