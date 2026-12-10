from pathlib import Path
import json,math

ROOT=Path(__file__).resolve().parent

def read_pgm(p):
    magic,dimensions,maximum,pixels=p.read_bytes().split(b'\n',3)
    assert magic==b'P5' and maximum==b'255'
    width,height=map(int,dimensions.split());assert len(pixels)==width*height
    return width,height,pixels

def corr(a,b):
    n=len(a);sa=sum(a);sb=sum(b)
    numerator=sum(x*y for x,y in zip(a,b))-sa*sb/n
    denominator=math.sqrt((sum(x*x for x in a)-sa*sa/n)*(sum(y*y for y in b)-sb*sb/n))
    return numerator/denominator if denominator else None

def compare(baseline,trial):
    w,h,a=read_pgm(ROOT/'captures'/baseline/'luma.pgm')
    ww,hh,b=read_pgm(ROOT/'captures'/trial/'luma.pgm');assert (w,h)==(ww,hh)
    source=[a[y*w+x] for y in range(32,h-32,8) for x in range(32,w-32,8)]
    results={}
    for label,hflip,vflip in [('none',False,False),('rawHorizontal',True,False),('rawVertical',False,True),('rawBoth',True,True)]:
        target=[b[(h-1-y if vflip else y)*w+(w-1-x if hflip else x)] for y in range(32,h-32,8) for x in range(32,w-32,8)]
        results[label]=round(corr(source,target),6)
    return dict(baseline=baseline,trial=trial,size=[w,h],lumaCorrelation=results)

if __name__=='__main__':
    findings=[compare('beforetrialawake3','trial3820xor04-2e65726a'),compare('beforetrialawake3','trial3820cfa-b87d323b')]
    out=ROOT/'analysis/frame-comparison.json';out.write_text(json.dumps(findings,indent=2))
    print(json.dumps(findings,indent=2))
