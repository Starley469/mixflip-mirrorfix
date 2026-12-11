"""Read-only inspection of the exact backed-up OV60A40 sensor module.

This is a structural research tool, not a patcher. A separate 0x3820/CFA
candidate was tested for one Camera2 configuration; all modes remain unverified.
This analyzer never writes a candidate to the phone.
"""
from pathlib import Path
import hashlib
import json
import re
import struct

ROOT=Path(__file__).resolve().parent
SOURCE=ROOT/'device-backup/odm/lib64/camera/com.qti.sensormodule.ruyi_ofilm_ov60a40_tele.bin'
EXPECTED='c52a0b93aae8f87281e48b76a54e04818253e42ddebc073631110141720896cf'

def analyze():
    data=SOURCE.read_bytes()
    if hashlib.sha256(data).hexdigest()!=EXPECTED:
        raise ValueError('This analyzer only describes the backed-up ROM version')
    if not data.startswith(b'QTI Chromatix Header'):
        raise ValueError('Unexpected header')
    # Header layout verified against section boundaries and symbol names.
    table_offset,table_size=0x240,0x3cc70
    data_offset,data_size=0x3cee8,0x327c8
    assert table_offset+table_size==0x3ceb0
    assert data_offset+data_size==len(data)-4
    entries={}
    for off in range(table_offset,table_offset+table_size,16):
        ident,relative,size,canonical=struct.unpack_from('<4I',data,off)
        if ident in entries or relative+size>data_size:
            raise ValueError('Invalid reference table')
        entries[ident]=dict(tableOffset=off,relativeOffset=relative,size=size,canonicalId=canonical)
    rows=[]
    for register in [0x0100,*range(0x3800,0x3824),0x5000,0x5001]:
        for match in re.finditer(re.escape(struct.pack('<I',register)),data[data_offset:data_offset+data_size]):
            absolute=data_offset+match.start()
            if absolute+36>len(data):continue
            fields=struct.unpack_from('<9I',data,absolute)
            if fields[1]!=1 or fields[3:7]!=(2,1,0,1):continue
            entry=entries.get(fields[2])
            if not entry or entry['size']!=4:continue
            value_offset=data_offset+entry['relativeOffset']
            value=struct.unpack_from('<I',data,value_offset)[0]
            if value>255:continue
            rows.append(dict(register=hex(register),recordOffset=hex(absolute),referenceId=fields[2],value=hex(value),valueOffset=hex(value_offset),**entry))
    result=dict(status='READ_ONLY_NOT_A_PATCH',sha256=EXPECTED,referenceCount=len(entries),records=rows)
    out=ROOT/'analysis/sensor-registers.json'
    out.write_text(json.dumps(result,indent=2),encoding='utf-8')
    print('References validated:',len(entries),'register candidates:',len(rows))
    for reg in ['0x3820','0x3821','0x3822']:
        selected=[r for r in rows if r['register']==reg]
        print(reg,'records',len(selected),'values',sorted(set(r['value'] for r in selected)))

if __name__=='__main__':analyze()
