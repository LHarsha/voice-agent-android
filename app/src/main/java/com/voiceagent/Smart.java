package com.voiceagent;

import android.content.Context;
import android.util.Log;

import org.json.JSONObject;

import java.io.IOException;

/**
 * Smart mode's switchboard: uses Groq first when it has a key (much faster), and Gemini
 * when Groq is out of free quota, busy or not set up. Both share the conversation, so a
 * follow-up still works when the other service answers it.
 */
public final class Smart {

    private static final String TAG = "VoiceAgent";

    private final Context ctx;
    private final Gemini gemini;
    private final Groq groq;

    public Smart(Context ctx) {
        this.ctx = ctx.getApplicationContext();
        gemini = new Gemini(this.ctx);
        groq = new Groq(this.ctx);
    }

    /** Smart mode is on when at least one key is saved. */
    public static boolean enabled(Context ctx) {
        return Gemini.enabled(ctx) || Groq.enabled(ctx);
    }

    public void clearHistory() {
        gemini.clearHistory();
        groq.clearHistory();
    }

    /** Blocking. Returns {say, action, args, expect_reply, fn}. */
    public JSONObject understand(String text) throws IOException {
        IOException groqError = null;
        if (Groq.enabled(ctx)) {
            try {
                JSONObject a = groq.understand(text);
                if (Gemini.enabled(ctx)) gemini.rememberOther(text, a);
                return a;
            } catch (IOException e) {
                groqError = e;
                Log.w(TAG, "Groq didn't answer, trying Gemini: " + e.getMessage());
            }
        }
        if (Gemini.enabled(ctx)) {
            try {
                JSONObject a = gemini.understand(text);
                if (Groq.enabled(ctx)) groq.remember(text, a);
                return a;
            } catch (IOException e) {
                // Report the more useful problem: a bad key beats "busy".
                if (groqError instanceof Gemini.KeyException && !(e instanceof Gemini.KeyException)) throw groqError;
                throw e;
            }
        }
        throw groqError != null ? groqError : new Gemini.KeyException("No key");
    }

    /** Blocking. A short spoken answer to a live question (news, scores, prices). */
    public String searchAnswer(String question) throws IOException {
        if (Groq.enabled(ctx)) {
            try {
                String results = WebSkills.searchContext(question);
                Log.d(TAG, "Free search feeds gave " + results.length() + " chars for \"" + question + "\"");
                if (!results.isEmpty()) return groq.answerFromResults(question, results);
            } catch (IOException e) {
                Log.w(TAG, "Groq search answer failed, trying Gemini: " + e.getMessage());
            }
        }
        if (Gemini.enabled(ctx)) return gemini.searchAnswer(question);
        throw new IOException("No search answer");
    }
}
