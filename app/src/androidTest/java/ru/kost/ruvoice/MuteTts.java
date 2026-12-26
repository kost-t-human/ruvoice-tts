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

    @Override protected int onIsLanguageAvailable(String lang, String country, String variant) { return "rus".equals(lang) || "ru".equals(lang) ? TextToSpeech.LANG_AVAILABLE : TextToSpeech.LANG_NOT_SUPPORTED; }
    @Override protected String[] onGetLanguage() { return new String[]{"rus", "RUS", ""}; }
    @Override protected int onLoadLanguage(String lang, String country, String variant) { return onIsLanguageAvailable(lang, country, variant); }
    @Override protected void onStop() {}
    @Override protected void onSynthesizeText(SynthesisRequest request, SynthesisCallback callback) {
        asked++; playing = true;
        if (fails) { callback.error(); return; }
        callback.start(24000, android.media.AudioFormat.ENCODING_PCM_16BIT, 1);
        callback.done();
    }
    @Override public void onDestroy() { playing = false; super.onDestroy(); }
}
