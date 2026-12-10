from pathlib import Path
import struct
import sys
sys.path.insert(0,str(Path(__file__).resolve().parent/'.tools'))
from elftools.elf.elffile import ELFFile
from capstone import Cs,CS_ARCH_ARM64,CS_MODE_ARM

ROOT=Path(__file__).resolve().parent

def analyze(path,terms):
    data=path.read_bytes()
    with path.open('rb') as f:
        elf=ELFFile(f)
        targets={}
        for term in terms:
            start=0
            while (pos:=data.find(term.encode()+b'\0',start))>=0:
                start=pos+1
                for seg in elf.iter_segments():
                    if seg['p_type']=='PT_LOAD' and seg['p_offset']<=pos<seg['p_offset']+seg['p_filesz']:
                        targets[seg['p_vaddr']+pos-seg['p_offset']]=term
        refs=[]
        text=elf.get_section_by_name('.text');code=text.data();base=text['sh_addr']
        for off in range(0,len(code)-32,4):
            word=struct.unpack_from('<I',code,off)[0]
            if word&0x9f000000 != 0x90000000:continue
            reg=word&31
            imm=((word>>29)&3)|(((word>>5)&0x7ffff)<<2)
            if imm&(1<<20):imm-=1<<21
            page=((base+off)&~4095)+(imm<<12)
            if not any((a&~4095)==page for a in targets):continue
            for delta in range(4,32,4):
                nxt=struct.unpack_from('<I',code,off+delta)[0]
                if nxt&0xffc00000 != 0x91000000 or (nxt>>5)&31!=reg:continue
                addr=page+((nxt>>10)&4095)
                if addr in targets:refs.append((off+delta,targets[addr],addr))
        out=[]
        for off,term,addr in refs:
            out.append(f'\n{term}: string VA {addr:#x}, xref VA {base+off:#x}')
            begin=max(0,off-80);end=min(len(code),off+100)
            for ins in Cs(CS_ARCH_ARM64,CS_MODE_ARM).disasm(code[begin:end],base+begin):
                out.append(f'{ins.address:08x} {ins.mnemonic:8} {ins.op_str}')
        dest=ROOT/'analysis'/(path.name+'.xrefs.txt');dest.write_text('\n'.join(out))
        print(path.name,'targets',targets,'xrefs',len(refs),'saved',dest)

if __name__=='__main__':
    analyze(ROOT/'device-backup/odm/lib64/hw/camera.qcom.so',['flipSettings','mirror','isMirror','masterSensorMirrorFlipSetting','auxSensorMirrorFlipSetting'])
    analyze(ROOT/'device-backup/odm/lib64/hw/camera.xiaomi.so',['xiaomi.flip.enabled'])
