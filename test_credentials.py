"""Offline credential precedence checks using the compiled CLI."""
import subprocess
from pathlib import Path
from tempfile import TemporaryDirectory

jar = Path('snmp-collector.jar')
if not jar.exists():
    jar = Path('target') / jar
v3 = """version="3"
user="test"
auth="SHA"
auth_password="testauth123"
priv_password="testpriv123"
"""
v2 = 'version="2c"\ncommunity="demo-read"\n'
with TemporaryDirectory() as tmp:
    root = Path(tmp)
    (root/'devices').mkdir()
    (root/'defaults.toml').write_bytes(Path('defaults.toml').read_bytes())
    def check(local, error=None):
        device = root/'devices'/'test.toml'
        device.write_text('ip="127.0.0.1"\n'+local)
        device.chmod(0o600)
        result = subprocess.run(['java','-Dfile.encoding=UTF-8','-jar',str(jar),'--config',tmp,'--check'],
                                capture_output=True, encoding='utf8')
        assert (result.returncode == 0) == (error is None), result
        if error:
            assert error in result.stderr, result.stderr
        assert 'testauth123' not in result.stderr
    check('', 'version')
    check(v3)
    check(v2)
    check('version="3"\nuser="test"', 'auth_password')
    check('version="2c"', 'community')
    pool = root/'credentials.toml'
    pool.write_text('[office]\n'+v3+'[legacy]\n'+v2)
    pool.chmod(0o600)
    check('')
    check('auth="SHA256"')
    check('auth_password=""', 'auth_password')
    check('priv_password="bad"', 'priv_password')
    check('credential="legacy"')
    check(v2)
    check('credential="legacy"\nversion="3"', 'user')
    check('credential="missing"\n'+v3)
    check('community="demo"', 'community')
print('PASS')
