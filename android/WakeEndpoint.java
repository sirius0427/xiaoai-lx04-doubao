import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.AudioTrack;
import android.media.MediaRecorder;
import android.os.SystemClock;
import android.util.Log;

/** Foreground-service local wake -> conversation -> standby loop. */
public final class WakeEndpoint {
    /** 60 ms chirp: instant evidence that the wake word landed. */
    private static void cue() {
        int rate=16000,n=rate*60/1000;
        short[] buf=new short[n];
        for(int i=0;i<n;i++){
            double env=Math.sin(Math.PI*i/n);
            buf[i]=(short)(2200*env*Math.sin(2*Math.PI*880*i/rate));
        }
        AudioTrack track=new AudioTrack(AudioManager.STREAM_MUSIC,rate,AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT,Math.max(buf.length*2,3200),AudioTrack.MODE_STATIC);
        try {
            track.write(buf,0,n);track.play();SystemClock.sleep(70);
        } finally { track.release(); }
    }
    private static boolean waitForWake(KwsEngine engine,long deadline) throws Exception {
        int min=AudioRecord.getMinBufferSize(16000,AudioFormat.CHANNEL_IN_STEREO,AudioFormat.ENCODING_PCM_16BIT);
        AudioRecord capture=new AudioRecord(MediaRecorder.AudioSource.MIC,16000,
            AudioFormat.CHANNEL_IN_STEREO,AudioFormat.ENCODING_PCM_16BIT,Math.max(min,32000));
        double previousInput=0,previousOutput=0,alpha=Math.exp(-2*Math.PI*60/16000),agcGain=12;
        try {
            if(capture.getState()!=AudioRecord.STATE_INITIALIZED) throw new IllegalStateException("Standby microphone unavailable");
            capture.startRecording();
            UiBridge.state("standby",false,false);
            short[] stereo=new short[640];
            int quiet=0;
            while(SessionControl.enabled && SystemClock.elapsedRealtime()<deadline) {
                if("wake".equals(SessionControl.poll())) {
                    UiBridge.state("connecting",true,true);return true;
                }
                int count=capture.read(stereo,0,stereo.length,AudioRecord.READ_NON_BLOCKING);
                if(count<0 || count%2!=0) throw new IllegalStateException("Standby capture failed");
                if(count==0) { SystemClock.sleep(5);continue; }
                // Silence gate: feed 500 ms of silence so the decoder flushes any
                // partial keyword, then skip inference until speech returns. Do NOT
                // reset the stream on short pauses: natural pauses inside “豆包豆包”
                // otherwise drop the first word before the second arrives.
                double energy=0;for(int i=0;i<count;i++){double v=stereo[i];energy+=v*v;}
                energy/=count;
                boolean quietChunk=energy<80;
                if(quietChunk) quiet++; else quiet=0;
                if(!(quietChunk && quiet>=25)) {
                    float[] mono=new float[count/2];
                    double[] filtered=new double[mono.length];
                    double sumSquares=0;
                    for(int i=0;i<mono.length;i++) {
                        double sample=stereo[2*i];
                        double f=alpha*(previousOutput+sample-previousInput);
                        previousInput=sample;previousOutput=f;
                        filtered[i]=f;sumSquares+=f*f;
                    }
                    double rms=Math.sqrt(sumSquares/mono.length);
                    if(rms>60) {
                        double desired=Math.max(1.0,Math.min(80.0,5000.0/rms));
                        agcGain+=(desired-agcGain)*0.8;
                    }
                    for(int i=0;i<mono.length;i++) {
                        double scaled=filtered[i]*agcGain;
                        mono[i]=(float)(Math.max(-32768,Math.min(32767,scaled))/32768.0);
                    }
                    boolean detected=engine.feed(mono);
                    if(detected) {
                        Log.i("DoubaoTiming","wake_hit="+SystemClock.elapsedRealtime());
                        UiBridge.state("connecting",true,true);cue();return true;
                    }
                }
            }
            return false;
        } finally {
            if(capture.getRecordingState()==AudioRecord.RECORDSTATE_RECORDING)capture.stop();
            capture.release();
        }
    }
    public static void runForever(String model,String config) throws Exception {
        PcmPlayer.context();SessionControl.enabled=true;
        UiBridge.state("standby",false,true);
        try(KwsEngine engine=new KwsEngine(model)) {
            SessionControl.engine=engine;
            while(SessionControl.enabled) {
                engine.reset();
                if(!waitForWake(engine,Long.MAX_VALUE))break;
                Log.i("DoubaoTiming","session_start="+SystemClock.elapsedRealtime());
                try {AudioEndpoint.run(new String[]{config});}
                catch(Exception e) {System.out.println("SESSION_FAILED "+e.getClass().getSimpleName());UiBridge.state("error",false,false);}
                SessionControl.clear();SystemClock.sleep(500);
            }
        } finally {SessionControl.engine=null;}
    }
}
