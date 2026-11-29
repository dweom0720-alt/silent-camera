package com.silentcam.app;

import android.content.Context;
import android.content.Intent;
import android.media.AudioManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.speech.RecognitionListener;
import android.speech.RecognizerIntent;
import android.speech.SpeechRecognizer;

import java.util.ArrayList;

/**
 * 음성 셔터: "찍어", "찰칵" 같은 말을 들으면 촬영.
 * 음성인식을 끊김 없이 계속 다시 켜고, 인식기가 내는 '삑' 소리는 듣는 동안 음소거한다.
 */
public class VoiceShutter {

    public interface Callback {
        void onWord(String word);
        void onState(boolean listening);
        void onFatal(String msg);
    }

    /** 이 말 중 하나가 들리면 촬영 (음성인식이 다르게 받아적는 경우도 포함) */
    private static final String[] WORDS = {"찍어", "찍자", "찍어줘", "찰칵", "찰깍", "철컥", "찰각", "촬영"};

    private final Context ctx;
    private final Callback cb;
    private final Handler h = new Handler(Looper.getMainLooper());
    private final AudioManager am;
    private SpeechRecognizer sr;
    private boolean on = false;
    private long coolUntil = 0;
    private int fails = 0;
    private final ArrayList<Integer> muted = new ArrayList<>();

    public VoiceShutter(Context c, Callback cb) {
        this.ctx = c;
        this.cb = cb;
        this.am = (AudioManager) c.getSystemService(Context.AUDIO_SERVICE);
    }

    public static boolean available(Context c) {
        return SpeechRecognizer.isRecognitionAvailable(c);
    }

    public boolean isOn() { return on; }

    public void start() {
        if (on) return;
        if (!available(ctx)) { cb.onFatal("이 폰에서 음성인식을 쓸 수 없습니다"); return; }
        h.removeCallbacksAndMessages(null); // 직전 끄기에서 예약된 소리 되돌리기 취소(계속 음소거 유지)
        on = true;
        fails = 0;
        muteBeeps(true);
        listen();
    }

    public void stop() {
        on = false;
        h.removeCallbacksAndMessages(null);
        if (sr != null) {
            try { sr.cancel(); sr.destroy(); } catch (Exception ignored) { }
            sr = null;
        }
        // 인식기가 끝날 때 내는 소리까지 막고 나서 소리 되돌림
        h.postDelayed(() -> { if (!on) muteBeeps(false); }, 400);
        cb.onState(false);
    }

    private void listen() {
        if (!on) return;
        try {
            if (sr == null) {
                sr = SpeechRecognizer.createSpeechRecognizer(ctx);
                sr.setRecognitionListener(listener);
            }
            Intent i = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
            i.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
            i.putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ko-KR");
            i.putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true);
            i.putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 5);
            i.putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true);
            i.putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, ctx.getPackageName());
            sr.startListening(i);
            cb.onState(true);
        } catch (Exception e) {
            again(800, true);
        }
    }

    /** 잠깐 쉬었다가 다시 듣기. reset이면 인식기를 새로 만듦 */
    private void again(long delay, boolean reset) {
        if (!on) return;
        if (reset && sr != null) {
            try { sr.destroy(); } catch (Exception ignored) { }
            sr = null;
        }
        h.removeCallbacksAndMessages(null);
        h.postDelayed(this::listen, delay);
    }

    private boolean check(Bundle b) {
        if (b == null) return false;
        ArrayList<String> list = b.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
        if (list == null) return false;
        for (String s : list) {
            if (s == null) continue;
            String t = s.replace(" ", "");
            for (String w : WORDS) {
                if (t.contains(w)) {
                    long now = SystemClock.uptimeMillis();
                    if (now < coolUntil) return true;
                    coolUntil = now + 1500; // 같은 말에 두 번 찍히지 않게
                    cb.onWord(w);
                    return true;
                }
            }
        }
        return false;
    }

    private final RecognitionListener listener = new RecognitionListener() {
        @Override public void onReadyForSpeech(Bundle p) { fails = 0; }
        @Override public void onBeginningOfSpeech() { }
        @Override public void onRmsChanged(float v) { }
        @Override public void onBufferReceived(byte[] b) { }
        @Override public void onEndOfSpeech() { }
        @Override public void onEvent(int t, Bundle p) { }

        @Override
        public void onPartialResults(Bundle b) {
            if (check(b) && sr != null) {
                // 찍은 뒤에는 듣기를 새로 시작해서 남은 말이 다시 걸리지 않게
                try { sr.cancel(); } catch (Exception ignored) { }
                again(250, false);
            }
        }

        @Override
        public void onResults(Bundle b) {
            check(b);
            again(150, false);
        }

        @Override
        public void onError(int err) {
            if (!on) return;
            if (err == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS) {
                on = false;
                muteBeeps(false);
                cb.onFatal("마이크 권한이 필요합니다");
                cb.onState(false);
                return;
            }
            boolean quiet = err == SpeechRecognizer.ERROR_NO_MATCH || err == SpeechRecognizer.ERROR_SPEECH_TIMEOUT;
            if (!quiet) fails++;
            if (fails > 8) { // 계속 실패하면 잠깐 길게 쉼
                fails = 0;
                again(5000, true);
                return;
            }
            boolean reset = err == SpeechRecognizer.ERROR_RECOGNIZER_BUSY || err == SpeechRecognizer.ERROR_CLIENT
                    || err == SpeechRecognizer.ERROR_SERVER || err == SpeechRecognizer.ERROR_NETWORK;
            again(quiet ? 100 : 600, reset);
        }
    };

    /** 음성인식 시작·끝 '삑' 소리 막기 (카메라 화면에 있는 동안만) */
    private void muteBeeps(boolean mute) {
        if (am == null) return;
        int[] streams = {AudioManager.STREAM_MUSIC, AudioManager.STREAM_SYSTEM, AudioManager.STREAM_NOTIFICATION};
        if (mute) {
            for (int s : streams) {
                try {
                    if (!am.isStreamMute(s)) {
                        am.adjustStreamVolume(s, AudioManager.ADJUST_MUTE, 0);
                        muted.add(s);
                    }
                } catch (Exception ignored) { } // 방해금지 설정 등으로 막히면 그냥 둠
            }
        } else {
            for (int s : muted) {
                try { am.adjustStreamVolume(s, AudioManager.ADJUST_UNMUTE, 0); } catch (Exception ignored) { }
            }
            muted.clear();
        }
    }
}
