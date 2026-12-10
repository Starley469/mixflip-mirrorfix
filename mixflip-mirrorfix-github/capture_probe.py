"""Run the local diagnostic APK and collect only its files and tag events."""
from pathlib import Path
import argparse,json,re,time
from inspect_device import read_remote
from run_temporary_trial import ROOT,root,adb

def capture(label,api='camera2',logical='3',physical='auto',zoom=1.0,delay=3500):
    if not re.fullmatch(r'[A-Za-z0-9_-]{1,60}',label):raise ValueError('Invalid label')
    remote='/sdcard/Android/data/com.hmx.camerafixprobe/files/'+label+'/'
    output=ROOT/'captures'/label;output.mkdir(parents=True,exist_ok=True)
    try:
        root('cmd media.camera watch start -m android.logicalMultiCamera.activePhysicalId,android.lens.focalLength,android.control.zoomRatio -c com.hmx.camerafixprobe')
        adb('shell','am','force-stop','com.hmx.camerafixprobe')
        root('pm grant --user 0 com.hmx.camerafixprobe android.permission.CAMERA; cmd appops set --uid com.hmx.camerafixprobe CAMERA foreground; cmd appops set com.hmx.camerafixprobe CAMERA allow; input keyevent 224')
        adb('shell','am','start','-W','-n','com.hmx.camerafixprobe/.ProbeActivity','--es','run',label,'--es','api',api,'--es','logical',logical,'--es','physical',physical,'--ef','zoom',str(zoom),'--ei','delay_ms',str(delay))
        for _ in range(48):
            time.sleep(.5)
            try:
                result=json.loads(read_remote('cat '+remote+'metadata.json'))
                if result.get('status'):
                    for name in ['metadata.json','luma.pgm','photo.jpg']:
                        try:(output/name).write_bytes(read_remote('cat '+remote+name))
                        except Exception:pass
                    print(json.dumps(result,ensure_ascii=False),flush=True)
                    return result
            except (ValueError,RuntimeError):pass
            except Exception:pass
        raise TimeoutError('Probe result not produced')
    finally:
        (output/'tag-watch.txt').write_text(root('cmd media.camera watch dump',check=False),encoding='utf-8')
        root('cmd media.camera watch stop; cmd media.camera watch clear',check=False)
        adb('shell','am','force-stop','com.hmx.camerafixprobe',check=False)

if __name__=='__main__':
    p=argparse.ArgumentParser();p.add_argument('--run',required=True);p.add_argument('--api',default='camera2');p.add_argument('--logical',default='3');p.add_argument('--physical',default='auto');p.add_argument('--zoom',type=float,default=1.0)
    a=p.parse_args();capture(a.run,a.api,a.logical,a.physical,a.zoom)
