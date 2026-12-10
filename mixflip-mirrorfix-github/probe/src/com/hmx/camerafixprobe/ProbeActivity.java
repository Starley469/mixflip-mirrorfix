package com.hmx.camerafixprobe;

import android.Manifest;
import android.app.Activity;
import android.content.pm.PackageManager;
import android.graphics.ImageFormat;
import android.graphics.SurfaceTexture;
import android.hardware.camera2.*;
import android.hardware.camera2.params.OutputConfiguration;
import android.hardware.camera2.params.SessionConfiguration;
import android.media.Image;
import android.media.ImageReader;
import android.os.*;
import android.util.Log;
import android.util.Size;
import android.view.Surface;
import android.view.WindowManager;
import android.widget.TextView;
import org.json.JSONObject;
import java.io.*;
import java.nio.ByteBuffer;
import java.util.*;

public class ProbeActivity extends Activity {
    private final String TAG="CameraFixProbe";
    private HandlerThread thread;
    private Handler worker;
    private CameraDevice camera;
    private android.hardware.Camera legacy;
    private SurfaceTexture legacyTexture;
    private CameraCaptureSession session;
    private ImageReader yuv, jpeg;
    private File output;
    private String physical, logical;
    private JSONObject info = new JSONObject();
    private boolean captureStarted, gotYuv, gotJpeg, done;
    private boolean resumed, started;
    private TextView text;

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        setShowWhenLocked(true);
        setTurnScreenOn(true);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        text=new TextView(this); text.setTextSize(22); text.setPadding(30,70,30,30);
        text.setText("正在测试相机原始输出…"); setContentView(text);
        logical=getIntent().getStringExtra("logical"); if(logical==null) logical="0";
        physical=getIntent().getStringExtra("physical"); if(physical==null) physical="3";
        if("auto".equals(physical)) physical=null;
        String run=getIntent().getStringExtra("run"); if(run==null) run="baseline";
        if(!run.matches("[a-zA-Z0-9_-]{1,60}")) throw new IllegalArgumentException("Bad run label");
        output=new File(getExternalFilesDir(null),run); output.mkdirs();
        thread=new HandlerThread("CameraProbe");thread.start();worker=new Handler(thread.getLooper());
        if(checkSelfPermission(Manifest.permission.CAMERA)!=PackageManager.PERMISSION_GRANTED)
            requestPermissions(new String[]{Manifest.permission.CAMERA},1);
    }

    @Override public void onRequestPermissionsResult(int r,String[] p,int[] g) {
        super.onRequestPermissionsResult(r,p,g);
        if(g.length>0 && g[0]==PackageManager.PERMISSION_GRANTED) queueStart();
        else fail(new SecurityException("Camera permission denied"));
    }

    @Override public void onResume(){super.onResume();resumed=true;queueStart();}
    @Override public void onPause(){resumed=false;if(worker!=null&&!done)worker.post(this::close);super.onPause();}
    private void queueStart(){
        if(resumed&&!started&&worker!=null&&checkSelfPermission(Manifest.permission.CAMERA)==PackageManager.PERMISSION_GRANTED){
            started=true;worker.postDelayed(this::start,1000);
        }
    }

    private void put(String key,Object value) {try{ info.put(key,value); }catch(Exception ignored){} }
    private void start() {
        try {
            if("camera1".equals(getIntent().getStringExtra("api"))){startLegacy();return;}
            CameraManager mgr=(CameraManager)getSystemService(CAMERA_SERVICE);
            put("cameraIds",Arrays.toString(mgr.getCameraIdList()));
            CameraCharacteristics lc=mgr.getCameraCharacteristics(logical);
            CameraCharacteristics pc=physical==null?lc:mgr.getCameraCharacteristics(physical);
            put("logical",logical);put("requestedPhysical",physical);
            put("availablePhysicalIds",lc.getPhysicalCameraIds().toString());
            put("sensorOrientation",pc.get(CameraCharacteristics.SENSOR_ORIENTATION));
            put("colorFilterArrangement",pc.get(CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT));
            ArrayList<String> interestingKeys=new ArrayList<>();
            for(CaptureRequest.Key<?> key:lc.getAvailableCaptureRequestKeys()){
                String name=key.getName().toLowerCase(Locale.ROOT);
                if(name.contains("flip")||name.contains("mirror")||name.contains("physical")||name.contains("sat")||name.contains("zoom"))interestingKeys.add(key.getName());
            }
            put("interestingRequestKeys",interestingKeys.toString());
            put("displayRotation",getWindowManager().getDefaultDisplay().getRotation());
            Size[] ys=pc.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP).getOutputSizes(ImageFormat.YUV_420_888);
            Size[] js=pc.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP).getOutputSizes(ImageFormat.JPEG);
            Size ysize=choose(ys),jsize=choose(js);
            put("yuvSize",ysize.toString());put("jpegSize",jsize.toString());
            yuv=ImageReader.newInstance(ysize.getWidth(),ysize.getHeight(),ImageFormat.YUV_420_888,3);
            jpeg=ImageReader.newInstance(jsize.getWidth(),jsize.getHeight(),ImageFormat.JPEG,2);
            yuv.setOnImageAvailableListener(r->receiveYuv(r),worker);
            jpeg.setOnImageAvailableListener(r->receiveJpeg(r),worker);
            mgr.openCamera(logical,new CameraDevice.StateCallback(){
                public void onOpened(CameraDevice d){camera=d;configure();}
                public void onDisconnected(CameraDevice d){fail(new IOException("Camera disconnected"));}
                public void onError(CameraDevice d,int err){fail(new IOException("Camera error "+err));}
            },worker);
            worker.postDelayed(()->{if(!done)fail(new IOException("Probe timeout"));},20000);
        } catch(Exception e){fail(e);}
    }

    private void startLegacy() {
        try {
            put("api","Camera1");
            int cameraId=Integer.parseInt(logical);put("requestedCamera1Id",cameraId);
            legacy=android.hardware.Camera.open(cameraId);
            android.hardware.Camera.CameraInfo ci=new android.hardware.Camera.CameraInfo();
            android.hardware.Camera.getCameraInfo(cameraId,ci);put("sensorOrientation",ci.orientation);
            android.hardware.Camera.Parameters p=legacy.getParameters();
            List<android.hardware.Camera.Size> sizes=p.getSupportedPreviewSizes();
            if(sizes==null||sizes.isEmpty())throw new IOException("No supported Camera1 preview sizes");
            android.hardware.Camera.Size best=sizes.get(0);long score=Long.MAX_VALUE;
            for(android.hardware.Camera.Size s:sizes){long q=Math.abs((long)s.width*3-(long)s.height*4)*10000L+Math.abs((long)s.width*s.height-1280L*960);if(q<score){best=s;score=q;}}
            p.setPreviewSize(best.width,best.height);p.setPreviewFormat(ImageFormat.NV21);
            put("yuvSize",best.width+"x"+best.height);
            if(p.isZoomSupported()){
                List<Integer> ratios=p.getZoomRatios();put("availableZoomRatios",ratios.toString());
                int target=Math.round(100*getIntent().getFloatExtra("zoom",1.0f));int index=0,diff=Integer.MAX_VALUE;
                for(int i=0;i<ratios.size();i++){int nd=Math.abs(ratios.get(i)-target);if(nd<diff){diff=nd;index=i;}}
                p.setZoom(index);put("selectedZoomIndex",index);put("selectedZoomRatio",ratios.get(index));
            }
            if(p.getSupportedFocusModes().contains(android.hardware.Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE))p.setFocusMode(android.hardware.Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE);
            p.setRotation(0);legacy.setParameters(p);
            legacyTexture=new SurfaceTexture(42);legacyTexture.setDefaultBufferSize(best.width,best.height);
            legacy.setPreviewTexture(legacyTexture);
            final int width=best.width,height=best.height;
            legacy.setPreviewCallback((bytes,c)->{
                if(!captureStarted||gotYuv||done)return;
                try(FileOutputStream f=new FileOutputStream(new File(output,"luma.pgm"))){
                    f.write(("P5\n"+width+" "+height+"\n255\n").getBytes("US-ASCII"));f.write(bytes,0,width*height);gotYuv=true;completeIfReady();
                }catch(Exception e){fail(e);}
            });
            legacy.startPreview();
            worker.postDelayed(()->{
                if(done)return;captureStarted=true;
                worker.postDelayed(()->{
                    if(done)return;
                    try{legacy.takePicture(null,null,(bytes,c)->{
                        try(FileOutputStream f=new FileOutputStream(new File(output,"photo.jpg"))){f.write(bytes);gotJpeg=true;completeIfReady();}catch(Exception e){fail(e);}
                    });}catch(Exception e){fail(e);}
                },500);
            },getIntent().getIntExtra("delay_ms",3500));
            worker.postDelayed(()->{if(!done)fail(new IOException("Legacy probe timeout"));},25000);
        }catch(Exception e){fail(e);}
    }

    private Size choose(Size[] sizes) throws IOException {
        if(sizes==null||sizes.length==0)throw new IOException("No supported output sizes");
        Size best=sizes[0]; long score=Long.MAX_VALUE;
        for(Size s:sizes) {
            long penalty=Math.abs((long)s.getWidth()*3-(long)s.getHeight()*4)*10000L;
            long candidate=penalty+Math.abs((long)s.getWidth()*s.getHeight()-1280L*960);
            if(candidate<score){score=candidate;best=s;}
        }
        return best;
    }

    private void configure(){
        try {
            ArrayList<OutputConfiguration> outs=new ArrayList<>();
            for(Surface s:new Surface[]{yuv.getSurface(),jpeg.getSurface()}){
                OutputConfiguration o=new OutputConfiguration(s); if(physical!=null)o.setPhysicalCameraId(physical);outs.add(o);
            }
            SessionConfiguration sc=new SessionConfiguration(SessionConfiguration.SESSION_REGULAR,outs,r->worker.post(r),new CameraCaptureSession.StateCallback(){
                public void onConfigured(CameraCaptureSession s){session=s;repeat();}
                public void onConfigureFailed(CameraCaptureSession s){fail(new IOException("Session configure failed"));}
            });
            camera.createCaptureSession(sc);
        }catch(Exception e){fail(e);}
    }

    private void repeat(){
        try {
            CaptureRequest.Builder b=camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
            b.addTarget(yuv.getSurface()); b.set(CaptureRequest.CONTROL_AF_MODE,CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE);
            float zoom=getIntent().getFloatExtra("zoom",1.0f);
            if(physical==null)b.set(CaptureRequest.CONTROL_ZOOM_RATIO,zoom);
            session.setRepeatingRequest(b.build(),new CameraCaptureSession.CaptureCallback(){
                public void onCaptureCompleted(CameraCaptureSession s,CaptureRequest r,TotalCaptureResult result){
                    put("lastActivePhysicalId",result.get(CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID));
                    put("physicalResultIds",result.getPhysicalCameraResults().keySet().toString());
                }
            },worker);
            worker.postDelayed(this::capture,getIntent().getIntExtra("delay_ms",3500));
        }catch(Exception e){fail(e);}
    }

    private void capture(){
        if(done)return;
        try{
            captureStarted=true;
            CaptureRequest.Builder b=camera.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE);
            b.addTarget(yuv.getSurface());b.addTarget(jpeg.getSurface());
            b.set(CaptureRequest.JPEG_ORIENTATION,0);b.set(CaptureRequest.JPEG_QUALITY,(byte)95);
            b.set(CaptureRequest.CONTROL_AF_MODE,CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE);
            if(physical==null)b.set(CaptureRequest.CONTROL_ZOOM_RATIO,getIntent().getFloatExtra("zoom",1.0f));
            session.capture(b.build(),new CameraCaptureSession.CaptureCallback(){
                public void onCaptureCompleted(CameraCaptureSession s,CaptureRequest r,TotalCaptureResult result){
                    put("captureActivePhysicalId",result.get(CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID));
                    put("capturePhysicalResultIds",result.getPhysicalCameraResults().keySet().toString());
                    put("exposureTime",result.get(CaptureResult.SENSOR_EXPOSURE_TIME));
                    saveInfo();
                }
                public void onCaptureFailed(CameraCaptureSession s,CaptureRequest r,CaptureFailure f){fail(new IOException("Capture failure "+f.getReason()));}
            },worker);
        }catch(Exception e){fail(e);}
    }

    private void receiveYuv(ImageReader r){
        Image im=null;
        try {
            im=r.acquireLatestImage();if(im==null || !captureStarted || gotYuv || done)return;
            Image.Plane p=im.getPlanes()[0];ByteBuffer buf=p.getBuffer();
            int w=im.getWidth(),h=im.getHeight(),row=p.getRowStride(),pixel=p.getPixelStride(),base=buf.position();
            try(FileOutputStream f=new FileOutputStream(new File(output,"luma.pgm"))){
                f.write(("P5\n"+w+" "+h+"\n255\n").getBytes("US-ASCII"));
                byte[] line=new byte[w];for(int yy=0;yy<h;yy++){
                    for(int xx=0;xx<w;xx++)line[xx]=buf.get(base+yy*row+xx*pixel);f.write(line);
                }
            }
            put("yuvTimestamp",im.getTimestamp());gotYuv=true;completeIfReady();
        }catch(Exception e){fail(e);}finally{if(im!=null)im.close();}
    }

    private void receiveJpeg(ImageReader r){
        Image im=null;
        try{
            im=r.acquireNextImage();if(im==null||done)return;
            ByteBuffer b=im.getPlanes()[0].getBuffer();byte[] bytes=new byte[b.remaining()];b.get(bytes);
            try(FileOutputStream f=new FileOutputStream(new File(output,"photo.jpg"))){f.write(bytes);}
            put("jpegTimestamp",im.getTimestamp());gotJpeg=true;completeIfReady();
        }catch(Exception e){fail(e);}finally{if(im!=null)im.close();}
    }

    private void saveInfo(){try(FileOutputStream f=new FileOutputStream(new File(output,"metadata.json"))){f.write(info.toString(2).getBytes("UTF-8"));}catch(Exception e){Log.e(TAG,"Metadata write error",e);}}
    private void completeIfReady(){if(gotYuv&&gotJpeg&&!done){done=true;put("status","OK");saveInfo();Log.i(TAG,"PROBE_OK "+output);worker.postDelayed(this::close,500);runOnUiThread(()->text.setText("原始 YUV / JPEG 已保存\n"+output.getName()));}}
    private void fail(Exception e){if(done)return;done=true;put("status","ERROR");put("error",e.toString());saveInfo();Log.e(TAG,"PROBE_FAILED",e);close();runOnUiThread(()->text.setText("测试失败："+e));}
    private void close(){if(session!=null){session.close();session=null;}if(camera!=null){camera.close();camera=null;}if(yuv!=null){yuv.close();yuv=null;}if(jpeg!=null){jpeg.close();jpeg=null;}if(legacy!=null){try{legacy.stopPreview();}catch(Exception ignored){}legacy.release();legacy=null;}if(legacyTexture!=null){legacyTexture.release();legacyTexture=null;}}
    @Override public void onDestroy(){if(worker!=null)worker.post(this::close);super.onDestroy();}
}
