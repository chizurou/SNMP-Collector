import asyncio,os,tempfile,json
from pathlib import Path
import pysnmp.hlapi.v3arch.asyncio as s
AUTH={'SHA256':s.USM_AUTH_HMAC192_SHA256}
from pysnmp.entity import config
from pysnmp.entity.rfc3413 import context,cmdrsp
from pysnmp.carrier.asyncio.dgram import udp
from types import SimpleNamespace
async def test():
    e=s.SnmpEngine()
    config.add_transport(e,udp.DOMAIN_NAME,udp.UdpTransport().open_server_mode(('127.0.0.1',16161)))
    config.add_v3_user(e,'test',AUTH['SHA256'],os.environ['SNMP_AUTH'],s.USM_PRIV_CFB128_AES,os.environ['SNMP_PRIV'])
    config.add_vacm_user(e,3,'test','authPriv',(1,3,6))
    config.add_v1_system(e,'local','demo-read')
    config.add_vacm_user(e,2,'local','noAuthNoPriv',(1,3,6))
    ctx=context.SnmpContext(e)
    responder=cmdrsp.GetCommandResponder(e,ctx)
    import shutil
    from openpyxl import load_workbook
    with tempfile.TemporaryDirectory() as t:
        root=Path(t)
        shutil.copy(Path(__file__).with_name('defaults.toml'),root)
        (root/'devices').mkdir()
        cred=root/"credentials.toml"
        cred.write_text("""[office]
version="3"
user="test"
auth_password="wrongpass123"
priv_password="privpass123"
[legacy]
version="2c"
community="wrong-read"
""")
        cred.chmod(0o600)
        for i in range(2):
            (root/'devices'/f'd{i}.toml').write_text(f"""ip="127.0.0.1"
port=16161
credential="{["office","legacy"][i]}"
{'auth_password="testpass123"' if i==0 else 'community="demo-read"'}
interval=1
{"by='name'" if i==0 else ""}
name="测试/A"
{"timestamp=false" if i==0 else ""}
""",encoding='utf8')
        proc=await asyncio.create_subprocess_exec("java","-jar","snmp-collector.jar","--config",str(root),"--out",str(root))
        await asyncio.sleep(4)
        if proc.returncode is None: proc.terminate()
        await proc.wait()
        for fmt in ['xlsx','txt','json']:
            assert len(list((root/'d0').glob('*.'+fmt)))==1
            assert len(list((root/'d1').glob('测试_A_127.0.0.1_????????_??????_??????.'+fmt)))>=2
        assert load_workbook(root/'d0/测试_A.xlsx').active.max_row==5
        assert len(json.loads((root/'d0/测试_A.json').read_text('utf8')))==4
        assert all("PySNMP" in f.read_text("utf8") for f in root.glob("*/*.json"))
        for f in root.glob('*/*.json'):
            assert list(json.loads(f.read_text('utf8'))[0])==['time','ip','vendor','name','metric','oid','status','value']
        cred.unlink()
        for i in range(2):
            device=root/'devices'/f'd{i}.toml'
            extra = 'version="3"\nuser="test"\npriv_password="privpass123"\n' if i==0 else 'version="2c"\n'
            device.write_text(extra+device.read_text(encoding='utf8')+'inherit_oids=false\n[oids]\nsysDescr="1.3.6.1.2.1.1.1.0"\n', encoding='utf8')
            device.chmod(0o600)
        proc=await asyncio.create_subprocess_exec("java","-jar","snmp-collector.jar","--config",str(root),"--once")
        assert await asyncio.wait_for(proc.wait(),20)==0
        assert len(list((root/'output').glob('*/*.json')))==2
    e.close_dispatcher()
    print('PASS')
os.environ['SNMP_AUTH']='testpass123'
os.environ['SNMP_PRIV']='privpass123'
asyncio.run(test())
