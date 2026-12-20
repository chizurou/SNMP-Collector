import static java.nio.charset.StandardCharsets.UTF_8;

import com.macasaet.fernet.*;
import java.nio.file.*;
import java.util.*;
import org.bouncycastle.crypto.generators.SCrypt;

class Vault {
  static String load(Path root, boolean seal) throws Exception {
    Path enc = root.resolve("credentials.enc"), src = root.resolve("credentials.toml");
    boolean locked = Files.exists(enc);
    if (locked && (seal || Files.exists(src))) throw new Exception("已有密文，请避免明密文共存");
    if (!locked && !Files.exists(src) && !seal) return "";
    if (!locked
        && Files.getFileStore(src).supportsFileAttributeView("posix")
        && Files.getPosixFilePermissions(src).stream().anyMatch(p -> !p.name().startsWith("OWNER")))
      throw new Exception("请设置 credentials.toml 权限为 600");
    byte[] raw = Files.readAllBytes(locked ? enc : src);
    if (!locked && !seal) return new String(raw, UTF_8);
    var con = Objects.requireNonNull(System.console(), "需要交互终端");
    char[] pass = con.readPassword("主口令 > ");
    byte[] salt = Arrays.copyOf(raw, 16);
    if (seal) {
      Main.parse(new String(raw, UTF_8));
      if (pass.length < 12 || !Arrays.equals(pass, con.readPassword("确认 > ")))
        throw new Exception("至少12字符且两次一致");
      new java.security.SecureRandom().nextBytes(salt);
    }
    var key = new Key(SCrypt.generate(new String(pass).getBytes(UTF_8), salt, 131072, 8, 1, 32));
    Arrays.fill(pass, ' ');
    if (seal) {
      var token = Token.generate(key, raw).serialise();
      Files.write(enc, salt, StandardOpenOption.CREATE_NEW);
      Files.writeString(enc, token, StandardOpenOption.APPEND);
      System.out.println("已生成 credentials.enc，请移走明文后验证");
      return "";
    }
    Validator<String> validator =
        new Validator<>() {
          public java.time.Duration getTimeToLive() {
            return java.time.Duration.ofDays(365000);
          }

          public java.util.function.Function<byte[], String> getTransformer() {
            return b -> new String(b, UTF_8);
          }
        };
    try {
      return validator.validateAndDecrypt(
          key, Token.fromString(new String(raw, 16, raw.length - 16, UTF_8)));
    } catch (Exception e) {
      throw new Exception("解密失败");
    }
  }
}
