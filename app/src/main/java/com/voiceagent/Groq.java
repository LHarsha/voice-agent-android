package com.voiceagent;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Groq (free API key from console.groq.com): runs open models very fast through an
 * OpenAI-compatible API. Uses the same actions and instructions as {@link Gemini}, so
 * {@link Smart} can use either one and fall back from one to the other.
 */
public final class Groq {

    private static final String TAG = "VoiceAgent";
    private static final String PREFS = "smart";
    static String baseUrl = "https://api.groq.com/openai/v1"; // replaced only in tests

    /** Best first. Only models this key actually lists are used; others are ignored. */
    private static final String[] PREFERRED = {
            "openai/gpt-oss-120b", "qwen/qwen3.8-27b", "moonshotai/kimi-k2-instruct", "llama-3.3-70b-versatile", "openai/gpt-oss-20b",
    };
    private static final long MODEL_LIST_MAX_AGE = 24 * 3600_000L;
    private static List<String> modelList;
    private static long modelListAt;
    private static final Map<String, Long> coolingUntil = new HashMap<>();
    /** Models that refused the reasoning setting, so we stop sending it. */
    private static final Map<String, Boolean> noReasoningParam = new HashMap<>();
    private static JSONArray openAiTools;

    private final Context ctx;
    /** Past exchanges in OpenAI chat format: user, assistant tool call, tool result, assistant reply. */
    private final List<List<JSONObject>> history = new ArrayList<>();
    private int callCounter;

    public Groq(Context ctx) {
        this.ctx = ctx == null ? null : ctx.getApplicationContext();
    }

    // ------------------------------------------------------------------ key storage

    public static String key(Context ctx) {
        return prefs(ctx).getString("groq_key", "").trim();
    }

    public static void setKey(Context ctx, String key) {
        prefs(ctx).edit().putString("groq_key", key == null ? "" : key.trim()).apply();
    }

    public static boolean enabled(Context ctx) {
        return !key(ctx).isEmpty();
    }

    private static SharedPreferences prefs(Context ctx) {
        return ctx.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    public void clearHistory() {
        history.clear();
    }

    // ------------------------------------------------------------------ understanding

    /** Blocking. Returns {say, action, args, expect_reply, fn} like {@link Gemini#understand}. */
    public JSONObject understand(String userText) throws IOException {
        String key = key(ctx);
        if (key.isEmpty()) throw new Gemini.KeyException("No Groq key");
        IOException last = null;
        for (String model : modelsToTry(key)) {
            try {
                JSONObject action = callTools(model, key, userText);
                remember(userText, action);
                return action;
            } catch (Gemini.KeyException e) {
                throw e;
            } catch (IOException e) {
                Log.w(TAG, "Groq failed on " + model + ": " + e.getMessage());
                last = e;
            }
        }
        throw last != null ? last : new IOException("No Groq model answered");
    }

    private JSONObject callTools(String model, String key, String userText) throws IOException {
        try {
            JSONArray messages = new JSONArray();
            messages.put(new JSONObject().put("role", "system").put("content", Gemini.systemPrompt()));
            for (List<JSONObject> ex : history) for (JSONObject m : ex) messages.put(m);
            messages.put(new JSONObject().put("role", "user").put("content", userText));
            JSONObject body = new JSONObject()
                    .put("model", model)
                    .put("messages", messages)
                    .put("tools", tools())
                    .put("tool_choice", "required")
                    .put("temperature", 0.3)
                    .put("max_completion_tokens", 1024);
            JSONObject msg = send(model, key, body, "tools").getJSONArray("choices").getJSONObject(0).getJSONObject("message");
            JSONArray calls = msg.optJSONArray("tool_calls");
            if (calls != null && calls.length() > 0) {
                JSONObject fn = calls.getJSONObject(0).getJSONObject("function");
                String args = fn.optString("arguments", "{}");
                JSONObject a = args.trim().isEmpty() ? new JSONObject() : new JSONObject(args);
                return Gemini.action(fn.getString("name"), a);
            }
            String text = msg.optString("content", "").trim();
            if (text.isEmpty() || text.equals("null")) throw new IOException(model + " gave no action");
            return Gemini.action("answer", new JSONObject().put("text", text));
        } catch (JSONException e) {
            throw new IOException("Couldn't read Groq's reply: " + e.getMessage());
        }
    }

    /** Save an exchange, including ones Gemini handled, so follow-ups work whichever service answers next. */
    public void remember(String userText, JSONObject action) {
        try {
            List<JSONObject> ex = new ArrayList<>();
            ex.add(new JSONObject().put("role", "user").put("content", userText));
            String id = "call_" + (++callCounter);
            JSONObject call = new JSONObject().put("id", id).put("type", "function").put("function", new JSONObject()
                    .put("name", action.optString("fn", "answer"))
                    .put("arguments", action.optJSONObject("args") == null ? "{}" : action.getJSONObject("args").toString()));
            ex.add(new JSONObject().put("role", "assistant").put("content", JSONObject.NULL).put("tool_calls", new JSONArray().put(call)));
            boolean asked = action.optBoolean("expect_reply");
            ex.add(new JSONObject().put("role", "tool").put("tool_call_id", id)
                    .put("content", asked ? "Said to the user. Their reply is the next message." : "Done."));
            String said = action.optString("say", "").trim();
            ex.add(new JSONObject().put("role", "assistant").put("content", said.isEmpty() ? "OK." : said));
            history.add(ex);
            while (history.size() > 6) history.remove(0);
        } catch (JSONException e) {
            history.clear();
        }
    }

    // ------------------------------------------------------------------ answers from search results

    /** Blocking. A short spoken answer to a live question, from free search results. */
    public String answerFromResults(String question, String results) throws IOException {
        String key = key(ctx);
        if (key.isEmpty()) throw new Gemini.KeyException("No Groq key");
        IOException last = null;
        for (String model : modelsToTry(key)) {
            try {
                JSONArray messages = new JSONArray()
                        .put(new JSONObject().put("role", "system").put("content", Gemini.searchStyle()
                                + " Use only the search results below. If they don't contain the answer, say you couldn't find it "
                                + "and mention the closest useful fact. Prefer the newest items.\n\nSearch results:\n" + results))
                        .put(new JSONObject().put("role", "user").put("content", question));
                JSONObject body = new JSONObject().put("model", model).put("messages", messages)
                        .put("temperature", 0.3).put("max_completion_tokens", 800);
                JSONObject msg = send(model, key, body, "answer-from-results").getJSONArray("choices").getJSONObject(0).getJSONObject("message");
                String t = msg.optString("content", "").replaceAll("(?s)<think>.*?</think>", "").replaceAll("[*#_`]", "").trim();
                if (!t.isEmpty() && !t.equals("null")) return t;
                last = new IOException(model + " gave an empty answer");
            } catch (Gemini.KeyException e) {
                throw e;
            } catch (JSONException e) {
                last = new IOException("Couldn't read Groq's reply: " + e.getMessage());
            } catch (IOException e) {
                last = e;
            }
        }
        throw last != null ? last : new IOException("No Groq model answered");
    }

    // ------------------------------------------------------------------ HTTP

    /** Sends one request (adding the reasoning setting where it helps) and returns the parsed reply. */
    private JSONObject send(String model, String key, JSONObject body, String label) throws IOException, JSONException {
        boolean reasoning = model.contains("gpt-oss") && !Boolean.TRUE.equals(noReasoningParam.get(model));
        if (reasoning) body.put("reasoning_effort", "low");
        if (model.contains("qwen3") && !Boolean.TRUE.equals(noReasoningParam.get(model))) body.put("reasoning_effort", "none");
        int[] status = new int[1];
        String[] remaining = new String[1];
        long t0 = System.currentTimeMillis();
        String resp = post(baseUrl + "/chat/completions", key, body.toString(), status, remaining);
        String msg = errorMessage(resp);
        Log.d(TAG, "Groq " + label + " " + model + " -> HTTP " + status[0] + " in " + (System.currentTimeMillis() - t0) + "ms"
                + (remaining[0] != null ? " (tokens left this minute: " + remaining[0] + ")" : "") + (status[0] >= 400 ? ": " + msg : ""));
        if (status[0] == 401 || status[0] == 403) {
            throw new Gemini.KeyException("Groq says the key isn't valid. Create a new key at console.groq.com and paste it again.");
        }
        if (status[0] == 400 && body.has("reasoning_effort") && msg.toLowerCase(Locale.ROOT).contains("reasoning")) {
            noReasoningParam.put(model, true);
            body.remove("reasoning_effort");
            return send(model, key, body, label);
        }
        if (status[0] == 429) {
            coolDown(model, 60_000L);
            throw new Gemini.RateLimitException("The free Groq limit is used up for now (" + model + ").");
        }
        if (status[0] == 404) {
            coolDown(model, 7 * 24 * 3600_000L);
            throw new IOException(model + " isn't available");
        }
        if (status[0] >= 500) {
            coolDown(model, 2 * 60_000L);
            throw new IOException(model + " is busy right now (" + status[0] + ")");
        }
        if (status[0] >= 400) throw new IOException("Groq error " + status[0] + " on " + model + ": " + msg);
        return new JSONObject(resp);
    }

    private static String post(String url, String key, String json, int[] status, String[] remainingTokens) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(6000);
        c.setReadTimeout(10000);
        c.setRequestMethod("POST");
        c.setDoOutput(true);
        c.setRequestProperty("Content-Type", "application/json; charset=utf-8");
        c.setRequestProperty("Authorization", "Bearer " + key);
        try {
            try (OutputStream out = c.getOutputStream()) {
                out.write(json.getBytes(StandardCharsets.UTF_8));
            }
            status[0] = c.getResponseCode();
            if (remainingTokens != null) remainingTokens[0] = c.getHeaderField("x-ratelimit-remaining-tokens");
            return read(status[0] >= 400 ? c.getErrorStream() : c.getInputStream());
        } finally {
            c.disconnect();
        }
    }

    private static String get(String url, String key, int[] status) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(6000);
        c.setReadTimeout(6000);
        c.setRequestProperty("Authorization", "Bearer " + key);
        try {
            status[0] = c.getResponseCode();
            return read(status[0] >= 400 ? c.getErrorStream() : c.getInputStream());
        } finally {
            c.disconnect();
        }
    }

    private static String read(InputStream in) throws IOException {
        if (in == null) return "";
        try (InputStream s = in) {
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = s.read(buf)) > 0) bo.write(buf, 0, n);
            return bo.toString("UTF-8");
        }
    }

    private static String errorMessage(String resp) {
        try {
            String m = new JSONObject(resp).getJSONObject("error").optString("message", resp);
            return m.length() > 200 ? m.substring(0, 200) + "…" : m;
        } catch (JSONException e) {
            return resp.length() > 200 ? resp.substring(0, 200) : resp;
        }
    }

    // ------------------------------------------------------------------ models

    private static synchronized void coolDown(String model, long ms) {
        coolingUntil.put(model, System.currentTimeMillis() + ms);
    }

    /** Ready models first, then ones that were busy a moment ago; at most three tries. */
    private List<String> modelsToTry(String key) {
        List<String> all = models(key);
        List<String> ready = new ArrayList<>(), cooling = new ArrayList<>();
        long now = System.currentTimeMillis();
        synchronized (Groq.class) {
            for (String m : all) {
                Long until = coolingUntil.get(m);
                (until != null && until > now ? cooling : ready).add(m);
            }
        }
        List<String> order = new ArrayList<>(ready);
        order.addAll(cooling);
        return order.size() > 3 ? order.subList(0, 3) : order;
    }

    private List<String> models(String key) {
        synchronized (Groq.class) {
            if (modelList != null && System.currentTimeMillis() - modelListAt < MODEL_LIST_MAX_AGE) return modelList;
        }
        List<String> listed = new ArrayList<>();
        try {
            int[] status = new int[1];
            String resp = get(baseUrl + "/models", key, status);
            if (status[0] == 401 || status[0] == 403) throw new Gemini.KeyException("Groq says the key isn't valid.");
            if (status[0] == 200) {
                JSONArray data = new JSONObject(resp).optJSONArray("data");
                for (int i = 0; data != null && i < data.length(); i++) {
                    JSONObject m = data.getJSONObject(i);
                    if (m.has("active") && !m.optBoolean("active", true)) continue;
                    listed.add(m.optString("id"));
                }
            }
            Log.d(TAG, "Groq models for this key (HTTP " + status[0] + "): " + listed);
        } catch (Gemini.KeyException e) {
            Log.w(TAG, e.getMessage());
        } catch (Exception e) {
            Log.w(TAG, "Couldn't list Groq models: " + e);
        }
        List<String> top = new ArrayList<>();
        for (String p : PREFERRED) if (listed.contains(p)) top.add(p);
        if (top.isEmpty()) {
            // Names changed: take any general chat model rather than nothing.
            for (String m : listed) {
                if (!m.matches(".*(whisper|orpheus|guard|safeguard|tts|playai|distil|compound).*") && top.size() < 3) top.add(m);
            }
        }
        if (top.isEmpty()) top.add(PREFERRED[0]);
        Log.d(TAG, "Groq model order: " + top);
        synchronized (Groq.class) {
            modelList = top;
            modelListAt = listed.isEmpty() ? 0 : System.currentTimeMillis();
        }
        return top;
    }

    // ------------------------------------------------------------------ tools

    /** Gemini's function declarations, converted to the OpenAI "tools" format. */
    private static synchronized JSONArray tools() throws JSONException {
        if (openAiTools != null) return openAiTools;
        JSONArray decl = Gemini.Tools.declarations();
        JSONArray out = new JSONArray();
        for (int i = 0; i < decl.length(); i++) {
            JSONObject d = decl.getJSONObject(i);
            JSONObject fn = new JSONObject().put("name", d.getString("name")).put("description", d.getString("description"));
            JSONObject params = d.has("parameters") ? lowerTypes(new JSONObject(d.getJSONObject("parameters").toString()))
                    : new JSONObject().put("type", "object").put("properties", new JSONObject());
            fn.put("parameters", params);
            out.put(new JSONObject().put("type", "function").put("function", fn));
        }
        openAiTools = out;
        return out;
    }

    /** Gemini writes types as "STRING"; JSON Schema wants "string". */
    private static JSONObject lowerTypes(JSONObject o) throws JSONException {
        Iterator<String> keys = o.keys();
        List<String> ks = new ArrayList<>();
        while (keys.hasNext()) ks.add(keys.next());
        for (String k : ks) {
            Object v = o.get(k);
            if (k.equals("type") && v instanceof String) o.put(k, ((String) v).toLowerCase(Locale.ROOT));
            else if (v instanceof JSONObject) lowerTypes((JSONObject) v);
        }
        return o;
    }
}
