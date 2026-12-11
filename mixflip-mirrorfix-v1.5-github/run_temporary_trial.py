"""One bounded bind-mount experiment, with host and on-device rollback.

No boot-persistent module is installed. The provider is restarted twice.
Do not run concurrently with camera use or with another trial.
"""
from pathlib import Path
import hashlib,json,shlex,subprocess,time,uuid,sys
from inspect_device import ADB,SERIAL,read_remote
from analyze_sensor_bin import ROOT,EXPECTED

TARGET='/odm/lib64/camera/com.qti.sensormodule.ruyi_ofilm_ov60a40_tele.bin'
WORK='/data/local/tmp/camera-system-fix'
PROVIDER='vendor.qti.camera.provider-service_64'

def adb(*args,check=True,timeout=30):
    return subprocess.run([ADB,'-s',SERIAL,*args],check=check,stdout=subprocess.PIPE,stderr=subprocess.PIPE,timeout=timeout)

def root(command,check=True):
    result=adb('shell','su -mm -c '+shlex.quote(command),check=check)
    return result.stdout.decode(errors='replace').strip()

def digest():return root('sha256sum '+TARGET).split()[0]

def restart():
    old=root('pidof '+PROVIDER)
    if not old or not all(p.isdigit() for p in old.split()):raise RuntimeError('Provider PID missing')
    root('kill -TERM '+old)
    for _ in range(60):
        time.sleep(.25)
        new=root('pidof '+PROVIDER,check=False)
        if new and new!=old:return new
    raise RuntimeError('Provider did not restart')

def wait_ready():
    for _ in range(20):
        state=root('dumpsys media.camera',check=False)
        if 'Number of camera devices: 10' in state:return
        time.sleep(.5)
    raise RuntimeError('Provider did not re-enumerate the original ten camera devices')

def main():
    with_cfa='--cfa' in sys.argv
    if not with_cfa and '--allow-known-bad' not in sys.argv:
        raise RuntimeError('The variant without CFA correction is known to turn images purple. Use --cfa.')
    meta=json.loads((ROOT/'experimental'/('candidate-cfa.json' if with_cfa else 'candidate.json')).read_text())
    candidate=ROOT/'experimental'/meta.get('file','ov60a40-3820-xor04-UNVERIFIED.bin')
    assert hashlib.sha256(candidate.read_bytes()).hexdigest()==meta['sha256']
    if digest()!=EXPECTED:raise RuntimeError('Original file hash mismatch; refusing trial')
    dump=read_remote('dumpsys media.camera').decode(errors='replace')
    if 'Active Camera Clients:\n[]' not in dump.replace('\r',''):
        raise RuntimeError('Camera is currently in use; refusing trial')
    token=uuid.uuid4().hex
    root('mkdir -p '+WORK+'; chown 2000:2000 '+WORK+'; chmod 0755 '+WORK)
    source=WORK+'/variant-'+token+'.bin'
    adb('push',str(candidate),source)
    root('chown root:root '+source+'; chmod 0644 '+source+'; chcon u:object_r:vendor_file:s0 '+source)
    watchdog=ROOT/'experimental/rollback-watchdog.sh'
    watchdog.write_text('#!/system/bin/sh\n'+
        'for i in $(seq 1 90); do\n'+
        '  sleep 1\n'+
        '  [ "$(cat '+WORK+'/trial.active 2>/dev/null)" = "'+token+'" ] || exit 0\n'+
        'done\n'+
        'umount '+TARGET+'\n'+
        'pidof '+PROVIDER+' | xargs -r kill -TERM\n'+
        'rm -f '+WORK+'/trial.active\n',encoding='utf-8',newline='\n')
    remote_watchdog=WORK+'/rollback-'+token+'.sh'
    adb('push',str(watchdog),remote_watchdog)
    root('printf %s '+token+' > '+WORK+'/trial.active')
    root('nohup sh '+remote_watchdog+' > '+WORK+'/watchdog.log 2>&1 < /dev/null &')
    log=dict(token=token,baselineHash=EXPECTED,candidateHash=meta['sha256'],restored=False)
    mounted=False
    try:
        root('mount --bind '+source+' '+TARGET);mounted=True
        if digest()!=meta['sha256']:raise RuntimeError('Global bind mount hash mismatch')
        log['trialProviderPid']=restart();print('Temporary candidate mounted; provider restarted',flush=True)
        wait_ready()
        log['providerFileHash']=root('sha256sum /proc/'+log['trialProviderPid']+'/root'+TARGET).split()[0]
        if log['providerFileHash']!=meta['sha256']:raise RuntimeError('Provider cannot see candidate file')
        run=('trial3820cfa-' if with_cfa else 'trial3820xor04-')+token[:8];log['run']=run
        adb('shell','am','force-stop','com.hmx.camerafixprobe')
        root('pm grant --user 0 com.hmx.camerafixprobe android.permission.CAMERA; cmd appops set --uid com.hmx.camerafixprobe CAMERA foreground; cmd appops set com.hmx.camerafixprobe CAMERA allow')
        root('input keyevent 224')
        adb('shell','am','start','-W','-n','com.hmx.camerafixprobe/.ProbeActivity','--es','run',run,'--es','logical','3','--es','physical','auto')
        remote='/sdcard/Android/data/com.hmx.camerafixprobe/files/'+run+'/'
        output=ROOT/'captures'/run;output.mkdir(parents=True,exist_ok=True)
        for _ in range(32):
            time.sleep(.5)
            try:
                data=read_remote('cat '+remote+'metadata.json')
                result=json.loads(data)
                if result.get('status'):
                    log['probe']=result
                    for name in ['metadata.json','luma.pgm','photo.jpg']:
                        try:(output/name).write_bytes(read_remote('cat '+remote+name))
                        except subprocess.CalledProcessError:pass
                    print('Probe',result.get('status'),flush=True)
                    break
            except (subprocess.CalledProcessError,json.JSONDecodeError):pass
        else:raise RuntimeError('Trial capture did not complete in time')
    except Exception as e:
        log['error']=repr(e)
        print('Trial error:',repr(e),flush=True)
    finally:
        adb('shell','am','force-stop','com.hmx.camerafixprobe',check=False)
        if log.get('trialProviderPid'):
            logs=adb('shell','logcat','-d','--pid='+log['trialProviderPid'],check=False).stdout
            (ROOT/'experimental'/('provider-'+token[:8]+'.log')).write_bytes(logs)
        if mounted:
            root('umount '+TARGET)
            log['restoredProviderPid']=restart()
            wait_ready()
        log['restoredHash']=digest();log['restored']=log['restoredHash']==EXPECTED
        if log['restored']:root('rm -f '+WORK+'/trial.active')
        (ROOT/'experimental/trial-result.json').write_text(json.dumps(log,indent=2),encoding='utf-8')
        (ROOT/'experimental'/('trial-result-'+token[:8]+'.json')).write_text(json.dumps(log,indent=2),encoding='utf-8')
        print('Original configuration restored:',log['restored'],flush=True)
        if not log['restored']:raise RuntimeError('Restoration verification failed; watchdog remains active')

if __name__=='__main__':main()
