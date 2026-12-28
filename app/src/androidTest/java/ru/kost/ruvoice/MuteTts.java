package ru.kost.ruvoice;

import android.speech.tts.SynthesisCallback;
import android.speech.tts.SynthesisRequest;
import android.speech.tts.TextToSpeech;
import android.speech.tts.TextToSpeechService;

/** Движок, который играет звук сам и нам его не отдает (так, видимо, устроен DmitryTTS): отвечает сразу, а "звучит", пока жив сервис. На Java и в
 * процессе тестового пакета, как TestDocs. Состояние спрашивают через TestDocsControl, метод "tts". */
public class MuteTts extends TextToSpeechService {
    static public volatile int asked = 0;
    static public volatile boolean playing = false;
    /** Ответить ошибкой, а не "готово". */
    static public volatile boolean fails = false;
    /** Говорит как DmitryTTS: по 20 мс на знак, "готово" в конце фразы, слушается остановки. */
    static public volatile boolean speaks = false;
    /** Отдает звук, как обычный движок. */
    static public volatile boolean gives = false;
    static public final java.util.List<String> said = java.util.Collections.synchronizedList(new java.util.ArrayList<String>());
    private volatile boolean stopped = false;

    @Override protected int onIsLanguageAvailable(String lang, String country, String variant) { return "rus".equals(lang) || "ru".equals(lang) ? TextToSpeech.LANG_AVAILABLE : TextToSpeech.LANG_NOT_SUPPORTED; }
    @Override protected String[] onGetLanguage() { return new String[]{"rus", "RUS", ""}; }
    @Override protected int onLoadLanguage(String lang, String country, String variant) { return onIsLanguageAvailable(lang, country, variant); }
    @Override protected void onStop() { stopped = true; }
    @Override protected void onSynthesizeText(SynthesisRequest request, SynthesisCallback callback) {
        asked++; playing = true;
        if (fails) { callback.error(); return; }
        String text = request.getCharSequenceText().toString(); said.add(text); stopped = false;
        callback.start(24000, android.media.AudioFormat.ENCODING_PCM_16BIT, 1);
        if (gives) { byte[] b = new byte[4096]; for (int i = 0; i < b.length; i++) b[i] = (byte) (i % 64); for (int i = 0; i < text.length() && !stopped; i++) callback.audioAvailable(b, 0, b.length); }
        if (speaks) {
            long until = android.os.SystemClock.elapsedRealtime() + text.length() * 20L;
            while (!stopped && android.os.SystemClock.elapsedRealtime() < until) android.os.SystemClock.sleep(5);
            playing = false; if (stopped) said.add("stop");
        }
        callback.done();
    }
    @Override public void onDestroy() { playing = false; super.onDestroy(); }
}
