import asyncio, tempfile, json, csv, shutil
from pathlib import Path
import pysnmp.hlapi.v3arch.asyncio as s
from pysnmp.entity import config
from pysnmp.entity.rfc3413 import context,cmdrsp
from pysnmp.carrier.asyncio.dgram import udp
from pysnmp.proto import rfc1902 as v
from openpyxl import load_workbook

async def test():
    e=s.SnmpEngine()
    config.add_transport(e,udp.DOMAIN_NAME,udp.UdpTransport().open_server_mode(('127.0.0.1',16163)))
    config.add_v3_user(e,'demo',s.USM_AUTH_HMAC96_SHA,'auth-demo',s.USM_PRIV_CFB128_AES,'priv-demo')
    config.add_vacm_user(e,3,'demo','authPriv',(1,3,6))
    config.add_v1_system(e,'local','demo-read')
    config.add_vacm_user(e,2,'local','noAuthNoPriv',(1,3,6))
    ctx=context.SnmpContext(e)
    builder=e.get_mib_builder()
    scalar,instance=builder.import_symbols('SNMPv2-SMI','MibScalar','MibScalarInstance')
    for oid,values in {
        '1.3.6.1.2.1.47.1.1.1.1.7':{1:'Chassis',2:'Slot',501:'Board'},
        '1.3.6.1.4.1.25506.2.6.1.1.1.1.12':{1:65535,2:65535,501:38},
        '1.3.6.1.2.1.2.2.1.2':{5:'GE1/0/1',17:'GE1/0/2'},
        '1.3.6.1.2.1.31.1.1.1.6':{5:123,17:456}
    }.items():
        root=tuple(map(int,oid.split('.')))
        cls=v.Integer32 if isinstance(next(iter(values.values())),int) else v.OctetString
        builder.export_symbols('TEST',scalar(root,cls()).setMaxAccess('read-only'),
            *[instance(root,(k,),cls(x)) for k,x in values.items()])
    handlers=[x(e,ctx) for x in (cmdrsp.GetCommandResponder,cmdrsp.NextCommandResponder,cmdrsp.BulkCommandResponder)]
    with tempfile.TemporaryDirectory() as tmp:
        root=Path(tmp)
        shutil.copy('defaults.toml',root)
        (root/'devices').mkdir()
        defaults=root/'defaults.toml'
        base=''.join(line for line in defaults.read_text().splitlines(True) if not line.startswith('include_'))
        defaults.write_text(base)
        for proto in ['2c','3']:
            auth='community="demo-read"' if proto=='2c' else 'user="demo"\nauth="SHA"\nauth_password="auth-demo"\npriv_password="priv-demo"'
            (root/'devices'/f'{proto}.toml').write_text(f'''ip="127.0.0.1"
port=16163
include_time={str(proto=='3').lower()}
include_status=true
include_oid={str(proto=='3').lower()}
name="demo"
version="{proto}"
{auth}
timestamp=false
inherit_oids=false
max_repetitions=2
[walk]
name="1.3.6.1.2.1.47.1.1.1.1.7"
temp="1.3.6.1.4.1.25506.2.6.1.1.1.1.12"
iface="1.3.6.1.2.1.2.2.1.2"
rx="1.3.6.1.2.1.31.1.1.1.6"
''')
        async def run(*args):
            p=await asyncio.create_subprocess_exec('java','-jar','snmp-collector.jar','--config',tmp,'--once',*args)
            return await asyncio.wait_for(p.wait(),25)
        assert await run()==0
        for p in (root/'output').glob('*/*.json'):
            rows=json.loads(p.read_text())
            assert len(rows)==10,rows
            assert [(r['index'],r['label'],r['status']) for r in rows if r['metric']=='temp']==[('1','Chassis','INVALID'),('2','Slot','INVALID'),('501','Board','OK')]
            assert [r['label'] for r in rows if r['metric']=='rx']==['GE1/0/1','GE1/0/2']
            expected=['ip','vendor','name','metric','status','value','index','label']
            if p.parent.name=='3':
                expected=['time','ip','vendor','name','metric','oid','status','value','index','label']
            assert list(rows[0])==expected
            sheet=load_workbook(p.with_suffix('.xlsx')).active
            assert list(sheet.values)[0]==tuple(expected)
            assert list(sheet.values)[1]==tuple(rows[0].values())
            with p.with_suffix('.txt').open(encoding='utf-8-sig') as f:
                assert list(csv.DictReader(f,delimiter='\t'))==rows
        assert len(list((root/'output').glob('*/*.json')))==2
        for f in (root/'devices').glob('*'):
            f.write_text(f.read_text().replace('max_repetitions=2','max_repetitions=0'))
        assert await run()==0
        keys='time ip vendor name oid status index label'.split()
        defaults.write_text(''.join(f'include_{k}=false\n' for k in keys)+base)
        for f in (root/'devices').glob('*'):
            text=''.join(line for line in f.read_text().splitlines(True) if not line.startswith('include_'))
            f.write_text(('include_ip=true\ninclude_index=true\n' if f.stem=='3' else '')+text)
        assert await run()==0
        for result in (root/'output').glob('*/*.json'):
            expected=['metric','value'] if result.parent.name=='2c' else ['ip','metric','value','index']
            rows=json.loads(result.read_text())
            assert list(rows[0])==expected and len(rows)==10
            assert [r['value'] for r in rows if r['metric']=='temp']==['65535','65535','38']
            with result.with_suffix('.txt').open(encoding='utf-8-sig') as stream:
                assert list(csv.DictReader(stream,delimiter='\t'))==rows
            sheet=load_workbook(result.with_suffix('.xlsx')).active
            assert list(sheet.values)==[tuple(expected)]+[tuple(r.values()) for r in rows]
        flat=root/'flat' 
        assert await run('--flat','--out',str(flat))==1  # same name and IP
        assert len(list(flat.glob('*')))==3
        defaults=root/'defaults.toml'
        defaults.write_text(defaults.read_text().replace('device_dir = true','device_dir = false'))
        dev=root/'devices'/'3.toml'
        dev.write_text('device_dir=true\n'+dev.read_text())
        mixed=root/'mixed'
        assert await run('--out',str(mixed))==0
        for ext in ['json','txt','xlsx']:
            assert (mixed/('demo_127.0.0.1.'+ext)).exists()
            assert (mixed/'3'/('demo_127.0.0.1.'+ext)).exists()
        assert await run('--device-dirs','--out',str(root/'dirs'))==0
        assert len(list((root/'dirs').glob('*/*.json')))==2
        assert await run('--flat','--device','3','--out',str(flat))==0
        assert not (flat/'3').exists()
        before=p.read_bytes()
        for f in (root/'devices').glob('*'):
            f.write_text('walk_limit=1\n'+f.read_text())
        assert await run()==1 and before==p.read_bytes()
    e.close_dispatcher()
    print('WALK PASS')
asyncio.run(test())
