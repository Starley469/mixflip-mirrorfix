"""Prepare one experimental, ROM-specific variant on the PC only.

0x3820 bit 2 plus the CFA row-swap was tested on this exact ROM for one
Camera2 configuration. Other modes and target-app scanning remain unverified.
Never distribute this as a fully verified camera fix.
"""
from pathlib import Path
import hashlib,json,struct,zlib,sys
from analyze_sensor_bin import ROOT,SOURCE,EXPECTED,analyze

if __name__=='__main__':
    analyze()
    original=SOURCE.read_bytes()
    report=json.loads((ROOT/'analysis/sensor-registers.json').read_text(encoding='utf-8'))
    blob=bytearray(original)
    value_refs={0:67,2:105,4:141,6:225}
    changes=[]
    cfa_changes=[]
    for row in report['records']:
        if row['register']!='0x3820':continue
        offset=int(row['recordOffset'],16)
        old=int(row['value'],16);new=old^4;ref=value_refs[new]
        # Verify target reference resolves to the intended existing value.
        ident,relative,size,canonical=struct.unpack_from('<4I',original,0x240+(ref-1)*16)
        assert ident==ref and size==4
        assert struct.unpack_from('<I',original,0x3cee8+relative)[0]==new
        struct.pack_into('<I',blob,offset+8,ref)
        changes.append(dict(recordOffset=hex(offset),old=hex(old),new=hex(new),oldRef=row['referenceId'],newRef=ref))
    assert len(changes)==15
    with_cfa='--cfa' in sys.argv
    if with_cfa:
        expected_cfa=[3,3,3,3,3,3,3,3,3,2,2,3,0,0]
        entry=struct.unpack_from('<4I',original,0x240+(62-1)*16)
        assert entry==(62,0x3da76-0x3cee8,14*364,62)
        for i,old in enumerate(expected_cfa):
            off=0x3da76+i*364+24
            assert struct.unpack_from('<I',original,off)[0]==old
            new=old^2  # CamX enum: BGGR, GBRG, GRBG, RGGB. V flip swaps rows.
            struct.pack_into('<I',blob,off,new)
            cfa_changes.append(dict(mode=i,offset=hex(off),old=old,new=new))
    struct.pack_into('<I',blob,len(blob)-4,zlib.crc32(blob[:-4]))
    changed={i for i,(a,b) in enumerate(zip(original,blob)) if a!=b}
    allowed=set(range(len(blob)-4,len(blob)))
    for c in changes:allowed.update(range(int(c['recordOffset'],16)+8,int(c['recordOffset'],16)+12))
    for c in cfa_changes:allowed.update(range(int(c['offset'],16),int(c['offset'],16)+4))
    assert changed.issubset(allowed) and len(blob)==len(original)
    dest=ROOT/'experimental';dest.mkdir(exist_ok=True)
    variant='ov60a40-3820-xor04'+('-cfa' if with_cfa else '')+'-UNVERIFIED.bin'
    (dest/variant).write_bytes(blob)
    meta=dict(status='EXPERIMENT_ONLY_NOT_VERIFIED',file=variant,sourceSha256=EXPECTED,sha256=hashlib.sha256(blob).hexdigest(),changedByteCount=len(changed),changes=changes,cfaChanges=cfa_changes)
    (dest/('candidate-cfa.json' if with_cfa else 'candidate.json')).write_text(json.dumps(meta,indent=2),encoding='utf-8')
    print(json.dumps({k:v for k,v in meta.items() if k not in ['changes','cfaChanges']}))
