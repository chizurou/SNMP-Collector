import tempfile,pexpect,pathlib
from cryptography.fernet import Fernet
import base64,hashlib
with tempfile.TemporaryDirectory() as d:
 f=pathlib.Path(d)/'credentials.toml'
 f.write_text('[test]\nversion="2c"')
 f.chmod(0o600)
 def run(arg,n):
  p=pexpect.spawn('java',['-jar','snmp-collector.jar','--config',d,arg],timeout=8)
  for i in range(n):
   p.expect('> ')
   p.sendline('testonlytest123')
  p.expect(pexpect.EOF)
  print(p.before.decode()[:350])
 run('--encrypt',2)
 enc=f.with_suffix('.enc')
 b=enc.read_bytes()
 key=Fernet(base64.urlsafe_b64encode(hashlib.scrypt(b'testonlytest123',salt=b[:16],n=131072,r=8,p=1,dklen=32,maxmem=300000000)))
 assert key.decrypt(b[16:])==f.read_bytes()
 enc.write_bytes(b[:16]+key.encrypt(f.read_bytes()))
 f.unlink()
 (f.parent/'devices').mkdir()
 (f.parent/'defaults.toml').touch()
 run('--check',1)
