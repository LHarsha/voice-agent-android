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
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TimeZone;

/**
 * "Smart mode": Google's Gemini model (free API key from aistudio.google.com) works out what
 * you meant and picks one of the app's actions using Gemini's built-in function calling.
 * {@link #understand} returns {say, action, args, expect_reply}, which {@link Brain} carries out.
 */
public final class Gemini {

    /**
     * Used only until we've asked Google which models this key can use (see {@link #models}).
     * "Lite" is much weaker at understanding, so it always goes last.
     */
    private static final String[] FALLBACK_MODELS = {"gemini-flash-latest", "gemini-flash-lite-latest"};
    private static final long MODEL_LIST_MAX_AGE = 24 * 3600_000L;
    /** Models that were busy or out of quota recently, and when to try them again. */
    private static final Map<String, Long> coolingUntil = new HashMap<>();
    private static List<String> modelList;
    private static long modelListAt;
    private static final String PREFS = "smart";
    private static final String TAG = "VoiceAgent";
    /** How many past exchanges to send along, so follow-ups like "make it 8 instead" work. */
    private static final int MAX_EXCHANGES = 6;

    public static final class KeyException extends IOException {
        KeyException(String m) { super(m); }
    }

    public static final class RateLimitException extends IOException {
        RateLimitException(String m) { super(m); }
    }

    private static final class BadRequest extends IOException {
        BadRequest(String m) { super(m); }
    }

    /** The model doesn't exist (any more) for this key. */
    private static final class Unavailable extends IOException {
        Unavailable(String m) { super(m); }
    }

    // ------------------------------------------------------------------ choosing models

    private static synchronized void coolDown(String model, long ms) {
        coolingUntil.put(model, System.currentTimeMillis() + ms);
    }

    /** Best models first, skipping ones that were busy a moment ago (unless every one is). */
    private List<String> modelsToTry(String key) {
        List<String> all = models(key);
        List<String> ready = new ArrayList<>(), cooling = new ArrayList<>();
        long now = System.currentTimeMillis();
        synchronized (Gemini.class) {
            for (String m : all) {
                Long until = coolingUntil.get(m);
                (until != null && until > now ? cooling : ready).add(m);
            }
        }
        // Lite is the true last resort: a strong model that was busy a few minutes ago is usually free again.
        // At most three strong models and one Lite per request, so a bad moment doesn't mean a long wait.
        List<String> order = new ArrayList<>();
        for (String m : ready) if (!m.contains("lite") && order.size() < 3) order.add(m);
        for (String m : cooling) if (!m.contains("lite") && order.size() < 3) order.add(m);
        for (String m : ready) if (m.contains("lite") && !hasLite(order)) order.add(m);
        for (String m : cooling) if (m.contains("lite") && !hasLite(order)) order.add(m);
        return order;
    }

    private static boolean hasLite(List<String> l) {
        for (String m : l) if (m.contains("lite")) return true;
        return false;
    }

    /**
     * Ask Google which models this key can use, and rank them: newest stable Flash first,
     * previews next, Lite last. Google retires model names often, so nothing is hard-coded.
     */
    private List<String> models(String key) {
        synchronized (Gemini.class) {
            if (modelList != null && System.currentTimeMillis() - modelListAt < MODEL_LIST_MAX_AGE) return modelList;
        }
        List<String> found = new ArrayList<>();
        try {
            int[] status = new int[1];
            String resp = get(baseUrl + "/v1beta/models?pageSize=1000", key, status);
            if (status[0] == 200) {
                JSONArray arr = new JSONObject(resp).optJSONArray("models");
                for (int i = 0; arr != null && i < arr.length(); i++) {
                    JSONObject m = arr.getJSONObject(i);
                    String name = m.optString("name").replace("models/", "");
                    JSONArray methods = m.optJSONArray("supportedGenerationMethods");
                    if (methods == null || !methods.toString().contains("\"generateContent\"")) continue;
                    if (!name.startsWith("gemini-") || !name.contains("flash")) continue;
                    if (name.matches(".*(image|tts|audio|live|embedding|robotics|computer-use|native).*")) continue;
                    found.add(name);
                }
            }
            Log.d(TAG, "Gemini models for this key (HTTP " + status[0] + "): " + found);
        } catch (Exception e) {
            Log.w(TAG, "Couldn't list Gemini models: " + e);
        }
        found.sort((a, b) -> Double.compare(rank(b), rank(a)));
        List<String> top = new ArrayList<>();
        boolean lite = false;
        for (String m : found) {
            if (top.size() >= 4) break;
            if (m.contains("lite")) {
                if (lite) continue;
                lite = true;
            }
            top.add(m);
        }
        for (String m : FALLBACK_MODELS) if (!top.contains(m)) top.add(m);
        // Lite at the very end.
        top.sort((a, b) -> Boolean.compare(a.contains("lite"), b.contains("lite")));
        Log.d(TAG, "Gemini model order: " + top);
        synchronized (Gemini.class) {
            modelList = top;
            modelListAt = found.isEmpty() ? 0 : System.currentTimeMillis(); // ask again next time if listing failed
        }
        return top;
    }

    /** Higher is better: version number, then stable over preview over experimental, Lite last. */
    static double rank(String name) {
        java.util.regex.Matcher v = java.util.regex.Pattern.compile("gemini-(\\d+(?:\\.\\d+)?)").matcher(name);
        double r = v.find() ? Double.parseDouble(v.group(1)) * 10 : 5;
        if (name.contains("lite")) r -= 1000;
        if (name.contains("exp")) r -= 3;
        else if (name.contains("preview")) r -= 1;
        if (name.endsWith("-latest")) r -= 0.5; // aliases often point at busy previews
        return r;
    }

    /** One back-and-forth: the user's words, the model's function call, our result, and what we said. */
    private final List<List<JSONObject>> history = new ArrayList<>();
    /** Which thinking setting each model accepted, so we don't repeat failed attempts. */
    private static final Map<String, String> workingMode = new HashMap<>();
    static String baseUrl = "https://generativelanguage.googleapis.com"; // replaced only in tests
    private final Context ctx;

    public Gemini(Context ctx) {
        this.ctx = ctx == null ? null : ctx.getApplicationContext();
    }

    // ------------------------------------------------------------------ key storage

    public static String key(Context ctx) {
        return prefs(ctx).getString("key", "").trim();
    }

    public static void setKey(Context ctx, String key) {
        prefs(ctx).edit().putString("key", key == null ? "" : key.trim()).apply();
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

    // ------------------------------------------------------------------ the call

    /** Blocking. Returns the chosen action: {say, action, args, expect_reply}. */
    public JSONObject understand(String userText) throws IOException {
        String key = key(ctx);
        if (key.isEmpty()) throw new KeyException("No key");
        JSONObject user = textContent("user", userText);
        IOException last = null;
        boolean allRateLimited = true;
        // Different models have separate free quotas, so a busy or missing model just means "try the next".
        for (String model : modelsToTry(key)) {
            try {
                JSONObject modelContent = callModel(model, key, user);
                JSONObject action = toAction(modelContent);
                remember(user, modelContent, action);
                return action;
            } catch (KeyException e) {
                Log.w(TAG, "Gemini key problem: " + e.getMessage());
                throw e; // same key for every model: no point trying others
            } catch (RateLimitException e) {
                Log.w(TAG, "Gemini rate limited: " + e.getMessage());
                coolDown(model, 60_000L);
                last = e;
            } catch (IOException e) {
                Log.w(TAG, "Gemini failed on " + model + ": " + e);
                coolDown(model, e instanceof Unavailable ? 7 * 24 * 3600_000L : 10 * 60_000L);
                last = e;
                allRateLimited = false;
            }
        }
        if (allRateLimited && last instanceof RateLimitException) throw (RateLimitException) last;
        throw last != null ? last : new IOException("No Gemini model answered");
    }

    /**
     * Thinking settings differ between model generations: Gemini 3+ takes thinkingLevel,
     * 2.5 takes thinkingBudget, and some reject one or the other. Try them in turn.
     * If every setting is refused, the saved conversation may be the problem, so try once without it.
     */
    private JSONObject callModel(String model, String key, JSONObject user) throws IOException {
        List<String> modes = new ArrayList<>();
        String known = workingMode.get(model);
        if (known != null) modes.add(known);
        String[] defaults = model.contains("2.5") ? new String[]{"budget-0", "none"} : new String[]{"level-low", "none", "budget-0"};
        for (String m : defaults) if (!modes.contains(m)) modes.add(m);
        IOException last = null;
        for (boolean withHistory : new boolean[]{true, false}) {
            if (!withHistory && history.isEmpty()) break;
            for (String mode : modes) {
                try {
                    JSONObject r = call(model, key, user, mode, withHistory);
                    workingMode.put(model, mode);
                    if (!withHistory) {
                        Log.w(TAG, "Gemini only worked without the conversation history; starting fresh");
                        history.clear();
                    }
                    return r;
                } catch (BadRequest e) {
                    last = e; // try the next thinking setting
                }
            }
        }
        throw last;
    }

    /** Returns the model's content object (its parts, including any thought signatures). */
    private JSONObject call(String model, String key, JSONObject user, String thinkingMode, boolean withHistory) throws IOException {
        try {
            JSONObject body = new JSONObject();
            body.put("systemInstruction", new JSONObject().put("parts", new JSONArray().put(new JSONObject().put("text", systemPrompt()))));
            JSONArray contents = new JSONArray();
            if (withHistory) for (List<JSONObject> ex : history) for (JSONObject c : ex) contents.put(c);
            contents.put(user);
            body.put("contents", contents);
            body.put("tools", new JSONArray().put(new JSONObject().put("functionDeclarations", Tools.declarations())));
            // ANY = the model must pick one of our functions (answer/ask_user cover plain talk).
            body.put("toolConfig", new JSONObject().put("functionCallingConfig", new JSONObject().put("mode", "ANY")));
            // Thinking tokens count against maxOutputTokens, so leave plenty of room for the answer.
            JSONObject gen = new JSONObject().put("maxOutputTokens", 4096);
            if (thinkingMode.equals("level-low")) gen.put("thinkingConfig", new JSONObject().put("thinkingLevel", "low"));
            if (thinkingMode.equals("budget-0")) gen.put("thinkingConfig", new JSONObject().put("thinkingBudget", 0));
            body.put("generationConfig", gen);

            String url = baseUrl + "/v1beta/models/" + model + ":generateContent";
            int[] status = new int[1];
            long t0 = System.currentTimeMillis();
            String resp = post(url, key, body.toString(), status);
            String msg = errorMessage(resp);
            Log.d(TAG, "Gemini " + model + " thinking=" + thinkingMode + (withHistory ? "" : " no-history")
                    + " -> HTTP " + status[0] + " in " + (System.currentTimeMillis() - t0) + "ms" + (status[0] >= 400 ? ": " + msg : ""));
            String lower = resp.toLowerCase(Locale.ROOT);
            if (lower.contains("api_key_invalid") || lower.contains("api key not valid") || lower.contains("api key expired")) {
                throw new KeyException("Google says the key isn't valid. Create a new key in Google AI Studio and paste it again.");
            }
            if (status[0] == 403) {
                throw new KeyException("Google refused the key (" + msg + "). Create the key in Google AI Studio, not Google Cloud.");
            }
            if (lower.contains("location is not supported")) {
                throw new KeyException("Gemini's free API isn't available in your region.");
            }
            if (status[0] == 429) throw new RateLimitException("The free Gemini limit is used up for now (" + model + ").");
            if (status[0] == 503 || status[0] == 500) throw new IOException(model + " is busy right now (" + status[0] + ")");
            if (status[0] == 404) throw new Unavailable(model + " isn't available");
            if (status[0] == 400) throw new BadRequest(model + ": " + msg);
            if (status[0] >= 400) throw new IOException("Gemini error " + status[0] + " on " + model + ": " + msg);

            JSONObject o = new JSONObject(resp);
            JSONArray cands = o.optJSONArray("candidates");
            if (cands == null || cands.length() == 0) {
                JSONObject fb = o.optJSONObject("promptFeedback");
                throw new IOException(model + " gave no answer" + (fb != null ? " (" + fb.optString("blockReason") + ")" : ""));
            }
            JSONObject cand = cands.getJSONObject(0);
            JSONObject cont = cand.optJSONObject("content");
            JSONArray parts = cont == null ? null : cont.optJSONArray("parts");
            if (parts == null || parts.length() == 0) {
                throw new IOException(model + " returned an empty answer (" + cand.optString("finishReason", "unknown") + ")");
            }
            if (!cont.has("role")) cont.put("role", "model");
            return cont;
        } catch (JSONException e) {
            throw new IOException("Couldn't read Gemini's reply: " + e.getMessage());
        }
    }

    /** Turn the model's function call (or, rarely, plain text) into the action Brain understands. */
    static JSONObject toAction(JSONObject modelContent) throws IOException {
        try {
            JSONArray parts = modelContent.getJSONArray("parts");
            StringBuilder text = new StringBuilder();
            for (int i = 0; i < parts.length(); i++) {
                JSONObject p = parts.getJSONObject(i);
                JSONObject fc = p.optJSONObject("functionCall");
                if (fc != null) {
                    // Several calls are possible ("text her and set an alarm"); we do the first.
                    JSONObject args = fc.optJSONObject("args");
                    return action(fc.optString("name"), args == null ? new JSONObject() : args);
                }
                if (!p.optBoolean("thought")) text.append(p.optString("text"));
            }
            String t = text.toString().trim();
            if (t.isEmpty()) throw new IOException("Gemini's reply had no action");
            return action("answer", new JSONObject().put("text", t));
        } catch (JSONException e) {
            throw new IOException("Couldn't read Gemini's reply: " + e.getMessage());
        }
    }

    /** A function call as Brain's action: {say, action, args, expect_reply, fn = the function's own name}. */
    static JSONObject action(String name, JSONObject args) throws JSONException {
        JSONObject out = new JSONObject().put("args", args).put("expect_reply", false).put("say", "").put("fn", name);
        switch (name) {
            case "answer":
                return out.put("action", "answer").put("say", args.optString("text"))
                        .put("expect_reply", args.optBoolean("wait_for_reply", false));
            case "ask_user":
                return out.put("action", "none").put("say", args.optString("question")).put("expect_reply", true);
            default:
                return out.put("action", name).put("say", args.optString("say", ""));
        }
    }

    /**
     * Save an exchange another service (Groq) handled, as plain text, so a follow-up that
     * reaches Gemini still knows what just happened.
     */
    public void rememberOther(String userText, JSONObject action) {
        try {
            List<JSONObject> ex = new ArrayList<>();
            ex.add(textContent("user", userText));
            String said = action.optString("say", "").trim();
            String did = "answer".equals(action.optString("fn")) ? "" : "[called " + action.optString("fn") + " "
                    + action.optJSONObject("args") + "] ";
            ex.add(textContent("model", (did + said).trim().isEmpty() ? "OK." : (did + said).trim()));
            history.add(ex);
            while (history.size() > MAX_EXCHANGES) history.remove(0);
        } catch (RuntimeException e) {
            history.clear();
        }
    }

    /**
     * Save the exchange in the shape Gemini expects: user text, the model's call (kept exactly,
     * because Gemini 3 checks its "thought signatures"), our function result, and what we said.
     */
    private void remember(JSONObject user, JSONObject modelContent, JSONObject action) {
        try {
            List<JSONObject> ex = new ArrayList<>();
            ex.add(user);
            ex.add(modelContent);
            JSONArray parts = modelContent.getJSONArray("parts");
            JSONArray responses = new JSONArray();
            boolean asked = action.optBoolean("expect_reply");
            for (int i = 0; i < parts.length(); i++) {
                JSONObject fc = parts.getJSONObject(i).optJSONObject("functionCall");
                if (fc == null) continue;
                String result = i == firstCall(parts)
                        ? (asked ? "Said to the user. Their reply is the next message." : "Done.")
                        : "Skipped: only one action at a time. Offer to do it next.";
                JSONObject fr = new JSONObject().put("name", fc.optString("name")).put("response", new JSONObject().put("result", result));
                if (fc.has("id")) fr.put("id", fc.get("id"));
                responses.put(new JSONObject().put("functionResponse", fr));
            }
            if (responses.length() > 0) {
                ex.add(new JSONObject().put("role", "user").put("parts", responses));
                String said = action.optString("say", "").trim();
                ex.add(textContent("model", said.isEmpty() ? "OK." : said));
            }
            history.add(ex);
            while (history.size() > MAX_EXCHANGES) history.remove(0);
        } catch (JSONException e) {
            history.clear();
        }
    }

    private static int firstCall(JSONArray parts) {
        for (int i = 0; i < parts.length(); i++) if (parts.optJSONObject(i) != null && parts.optJSONObject(i).has("functionCall")) return i;
        return -1;
    }

    private static String errorMessage(String resp) {
        try {
            String m = new JSONObject(resp).getJSONObject("error").optString("message", resp);
            return m.length() > 200 ? m.substring(0, 200) + "…" : m;
        } catch (JSONException e) {
            return resp.length() > 200 ? resp.substring(0, 200) : resp;
        }
    }

    private static JSONObject textContent(String role, String text) {
        try {
            return new JSONObject().put("role", role).put("parts", new JSONArray().put(new JSONObject().put("text", text)));
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String post(String url, String key, String json, int[] status) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(8000);
        c.setReadTimeout(12000);
        c.setRequestMethod("POST");
        c.setDoOutput(true);
        c.setRequestProperty("Content-Type", "application/json; charset=utf-8");
        c.setRequestProperty("x-goog-api-key", key);
        try {
            try (OutputStream out = c.getOutputStream()) {
                out.write(json.getBytes(StandardCharsets.UTF_8));
            }
            status[0] = c.getResponseCode();
            InputStream in = status[0] >= 400 ? c.getErrorStream() : c.getInputStream();
            if (in == null) return "";
            try (InputStream s = in) {
                ByteArrayOutputStream bo = new ByteArrayOutputStream();
                byte[] buf = new byte[8192];
                int n;
                while ((n = s.read(buf)) > 0) bo.write(buf, 0, n);
                return bo.toString("UTF-8");
            }
        } finally {
            c.disconnect();
        }
    }

    private static String get(String url, String key, int[] status) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(8000);
        c.setReadTimeout(8000);
        c.setRequestProperty("x-goog-api-key", key);
        try {
            status[0] = c.getResponseCode();
            InputStream in = status[0] >= 400 ? c.getErrorStream() : c.getInputStream();
            if (in == null) return "";
            try (InputStream s = in) {
                ByteArrayOutputStream bo = new ByteArrayOutputStream();
                byte[] buf = new byte[8192];
                int n;
                while ((n = s.read(buf)) > 0) bo.write(buf, 0, n);
                return bo.toString("UTF-8");
            }
        } finally {
            c.disconnect();
        }
    }

    // ------------------------------------------------------------------ answers from the web

    /** Google Search inside Gemini isn't free on every key; once refused, don't ask again for a while. */
    private static long groundingBlockedUntil;

    /**
     * Blocking. Answers a question that needs live information (news, scores, prices, opening
     * hours) and returns a short spoken answer. First tries Gemini's own Google Search; if this
     * key has no free quota for that, it reads free search results (Bing and Google News feeds)
     * and lets Gemini answer from those.
     */
    public String searchAnswer(String question) throws IOException {
        String key = key(ctx);
        if (key.isEmpty()) throw new KeyException("No key");
        String style = searchStyle();
        if (System.currentTimeMillis() > groundingBlockedUntil) {
            try {
                JSONArray tools = new JSONArray().put(new JSONObject().put("google_search", new JSONObject()));
                return simpleText("search", style + " Search Google first.", question, tools);
            } catch (RateLimitException e) {
                groundingBlockedUntil = System.currentTimeMillis() + 6 * 3600_000L;
                Log.d(TAG, "Google Search in Gemini isn't available on this key; using free search feeds");
            } catch (JSONException e) {
                throw new IOException(e.getMessage());
            } catch (IOException e) {
                Log.w(TAG, "Gemini search failed: " + e);
            }
        }
        String results = WebSkills.searchContext(question);
        Log.d(TAG, "Free search feeds gave " + results.length() + " chars for \"" + question + "\"");
        if (results.isEmpty()) throw new IOException("No search results");
        try {
            return simpleText("answer-from-results", style
                    + " Use only the search results below. If they don't contain the answer, say you couldn't find it "
                    + "and mention the closest useful fact. Prefer the newest items.\n\nSearch results:\n" + results, question, null);
        } catch (JSONException e) {
            throw new IOException(e.getMessage());
        }
    }

    /**
     * One plain text request, best model first. With tools (Google Search), a 429 means this key has
     * no free quota for the tool, so it's reported at once instead of burning through every model.
     */
    private String simpleText(String label, String system, String user, JSONArray tools) throws IOException, JSONException {
        String key = key(ctx);
        IOException last = null;
        for (String model : modelsToTry(key)) {
            JSONObject body = new JSONObject();
            body.put("systemInstruction", new JSONObject().put("parts", new JSONArray().put(new JSONObject().put("text", system))));
            body.put("contents", new JSONArray().put(textContent("user", user)));
            if (tools != null) body.put("tools", tools);
            JSONObject gen = new JSONObject().put("maxOutputTokens", 2048);
            String mode = workingMode.get(model);
            if ("level-low".equals(mode)) gen.put("thinkingConfig", new JSONObject().put("thinkingLevel", "low"));
            if ("budget-0".equals(mode)) gen.put("thinkingConfig", new JSONObject().put("thinkingBudget", 0));
            body.put("generationConfig", gen);
            int[] status = new int[1];
            long t0 = System.currentTimeMillis();
            String resp;
            try {
                resp = post(baseUrl + "/v1beta/models/" + model + ":generateContent", key, body.toString(), status);
            } catch (IOException e) {
                coolDown(model, 3 * 60_000L);
                last = e;
                continue;
            }
            Log.d(TAG, "Gemini " + label + " " + model + " -> HTTP " + status[0] + " in " + (System.currentTimeMillis() - t0) + "ms"
                    + (status[0] >= 400 ? ": " + errorMessage(resp) : ""));
            if (status[0] == 429) {
                if (tools != null) throw new RateLimitException("No free quota for this tool");
                coolDown(model, 60_000L);
                last = new RateLimitException("The free Gemini limit is used up for now.");
                continue;
            }
            if (status[0] == 503 || status[0] == 500) { coolDown(model, 10 * 60_000L); last = new IOException(model + " is busy"); continue; }
            if (status[0] == 404) { coolDown(model, 7 * 24 * 3600_000L); last = new IOException(model + " isn't available"); continue; }
            if (status[0] >= 400) { last = new IOException("Gemini error " + status[0] + ": " + errorMessage(resp)); continue; }
            JSONArray cands = new JSONObject(resp).optJSONArray("candidates");
            JSONObject cont = cands == null || cands.length() == 0 ? null : cands.getJSONObject(0).optJSONObject("content");
            JSONArray parts = cont == null ? null : cont.optJSONArray("parts");
            StringBuilder sb = new StringBuilder();
            for (int i = 0; parts != null && i < parts.length(); i++) {
                JSONObject p = parts.getJSONObject(i);
                if (!p.optBoolean("thought")) sb.append(p.optString("text"));
            }
            String t = sb.toString().replaceAll("\\[\\d+(,\\s*\\d+)*\\]", "").replaceAll("[*#_`]", "").trim();
            if (!t.isEmpty()) return t;
            last = new IOException(model + " gave an empty answer");
        }
        throw last != null ? last : new IOException("No Gemini model answered");
    }

    // ------------------------------------------------------------------ instructions

    /** How answers to live questions should sound (shared with {@link Groq}). */
    static String searchStyle() {
        String nowText = new SimpleDateFormat("EEEE, d MMMM yyyy, HH:mm", Locale.US).format(new Date());
        return "You answer questions for a voice assistant in India. It is now " + nowText + ". "
                + "Reply in at most 2 short spoken sentences: no lists, no markdown, no links, no citations. "
                + "Give the actual answer (numbers, names, times, scores), not advice to search.";
    }

    /** The assistant's instructions (shared with {@link Groq}). */
    static String systemPrompt() {
        Date now = new Date();
        String nowText = new SimpleDateFormat("EEEE, d MMMM yyyy, HH:mm", Locale.US).format(now);
        String iso = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm", Locale.US).format(now);
        String tz = TimeZone.getDefault().getID();
        String country = Locale.getDefault().getCountry();
        return "You are Voice Agent, a friendly, capable voice assistant on the user's Android phone, like Siri. "
                + "The user speaks; their words come from speech recognition, so expect mis-hearings, missing punctuation, "
                + "filler words and Indian English (names like Amma, Appa, Anna, Didi are family members). "
                + "Work out what they most likely meant and act.\n"
                + "Current local time: " + nowText + " (" + iso + ", time zone " + tz + "). Country: " + country + ".\n\n"
                + "Always respond by calling exactly one function.\n"
                + "- Do the task with the matching function rather than talking about it.\n"
                + "- Use answer for questions, facts, advice, math and chit-chat. Speak like a person: short, natural, "
                + "at most 2 sentences, no lists, no emoji, no markdown.\n"
                + "- Use ask_user only when something essential is missing (e.g. who to call). Ask one short question.\n"
                + "- The conversation so far matters. If your last turn asked a question, the user's message is the answer: "
                + "finish that task. Follow-ups like \"make it 8 instead\", \"text her too\" or \"what about tomorrow\" refer to the last task.\n"
                + "- Resolve relative times (\"in 20 minutes\", \"tomorrow morning\" = 09:00, \"tonight\" = 20:00, "
                + "\"evening\" = 18:00) into absolute local times. \"Wake me up at 7\" means 07:00. An alarm time without am/pm "
                + "means the next time it comes round, preferring morning for wake-ups.\n"
                + "- To do something later (\"call mom in 10 minutes\", \"text Raj at 9\"), set a reminder for that time, "
                + "e.g. text \"Call Mom\". For \"in N minutes/hours\" use in_minutes instead of at.\n"
                + "- When asked to make or write something (a shopping list, ingredients, a plan, a message idea), write the real "
                + "content yourself from your knowledge, e.g. the actual vegetables for tomato curry. If they asked for a list or note, "
                + "save the full content with note_add; otherwise just answer.\n"
                + "- \"Call X on WhatsApp\" or \"WhatsApp call X\" is whatsapp_call, not a WhatsApp message.\n"
                + "- Keep the user's own words for message text. If a message has no text yet, call sms/whatsapp without message: the app asks.\n"
                + "- Contact names: pass them as the user said them (\"Mom\", \"Priya\"); the phone finds the match.\n"
                + "- Answer stable facts (heights, distances, history, science, definitions, how-to, recipes) yourself with answer. "
                + "Use web_search only for things that change: news, scores, prices, showtimes, opening hours, recent events. "
                + "Never invent live data; weather has its own function.\n"
                + "- If none of the functions can do what was asked, say so briefly with answer and suggest what you can do.";
    }

    // ------------------------------------------------------------------ function declarations

    /** The actions the app can do, described for Gemini's function calling. */
    static final class Tools {
        private static JSONArray cached;

        static synchronized JSONArray declarations() throws JSONException {
            if (cached != null) return cached;
            JSONArray a = new JSONArray();
            a.put(fn("answer", "Speak a reply: answers to questions, facts, explanations, advice, math, conversions, chit-chat.",
                    p("text", "STRING", "What to say aloud. Short and natural, at most 2 sentences.", true),
                    p("wait_for_reply", "BOOLEAN", "True if the reply ends with a question to the user and you want to hear their answer.", false)));
            a.put(fn("ask_user", "Ask the user for missing information needed to do their task.",
                    p("question", "STRING", "One short question.", true)));
            a.put(fn("call", "Place a normal phone call.",
                    p("contact", "STRING", "Contact name as the user said it, e.g. Mom.", false),
                    p("number", "STRING", "Phone number digits, if the user said a number.", false)));
            a.put(fn("whatsapp_call", "Start a WhatsApp voice or video call.",
                    p("contact", "STRING", "Contact name as the user said it.", true),
                    p("video", "BOOLEAN", "True for a video call.", false)));
            a.put(fn("video_call", "Start a video call (uses WhatsApp).",
                    p("contact", "STRING", "Contact name as the user said it.", true)));
            a.put(fn("sms", "Send a text message (SMS).",
                    p("contact", "STRING", "Contact name as the user said it.", false),
                    p("number", "STRING", "Phone number digits.", false),
                    p("message", "STRING", "Message text in the user's words. Omit if not given yet.", false)));
            a.put(fn("whatsapp", "Send a WhatsApp message.",
                    p("contact", "STRING", "Contact name as the user said it.", false),
                    p("number", "STRING", "Phone number digits.", false),
                    p("message", "STRING", "Message text in the user's words. Omit if not given yet.", false)));
            a.put(fn("email", "Write an email.",
                    p("to", "STRING", "Email address.", false), p("subject", "STRING", "Subject.", false), p("body", "STRING", "Body text.", false)));
            a.put(fn("open_app", "Open an app on the phone.", p("name", "STRING", "App name, e.g. Instagram.", true)));
            a.put(fn("play_music", "Play music.",
                    p("query", "STRING", "Song, artist, album or playlist. Empty string for anything.", true),
                    pe("app", "Music app, only if the user named one.", false, "spotify", "youtube", "youtube music", "jiosaavn", "gaana", "wynk", "amazon music")));
            a.put(fn("media", "Control what's playing.", pe("command", "What to do.", true, "pause", "resume", "next", "previous")));
            a.put(fn("set_alarm", "Set an alarm.",
                    p("hour", "INTEGER", "Hour 0-23.", true), p("minute", "INTEGER", "Minute 0-59.", true),
                    p("date", "STRING", "YYYY-MM-DD, only if not the next occurrence.", false), p("label", "STRING", "Alarm label.", false)));
            a.put(fn("set_timer", "Start a countdown timer.", p("seconds", "INTEGER", "Length in seconds.", true)));
            a.put(fn("show_alarms", "Show the user's alarms."));
            a.put(fn("show_timers", "Show running timers."));
            a.put(fn("reminder", "Set a reminder notification at a time. Also use it for doing something later, e.g. calling someone.",
                    p("text", "STRING", "What to remind about, e.g. Call Mom.", true),
                    p("at", "STRING", "Local time YYYY-MM-DDTHH:MM, for clock times.", false),
                    p("in_minutes", "INTEGER", "For relative times like 'in 5 minutes': minutes from now.", false)));
            a.put(fn("calendar_add", "Add a calendar event.",
                    p("title", "STRING", "Event title.", true), p("start", "STRING", "Local start YYYY-MM-DDTHH:MM.", true),
                    p("minutes", "INTEGER", "Duration in minutes.", false)));
            a.put(fn("calendar_read", "Read the user's calendar events.", pe("day", "Which day.", true, "today", "tomorrow")));
            a.put(fn("note_add", "Save a note.", p("text", "STRING", "Note text.", true)));
            a.put(fn("notes_read", "Read the user's saved notes aloud."));
            a.put(fn("navigate", "Start turn-by-turn directions.",
                    p("destination", "STRING", "Place or address.", true), pe("mode", "Travel mode.", false, "drive", "walk", "bike")));
            a.put(fn("map_search", "Find places nearby on the map, e.g. petrol pumps.", p("query", "STRING", "What to find.", true)));
            a.put(fn("my_location", "Tell the user where they are right now (their current area or address)."));
            a.put(fn("weather", "Get the weather forecast.",
                    p("place", "STRING", "City. Omit for the user's current location.", false), pe("day", "Which day.", true, "today", "tomorrow")));
            a.put(fn("time_in", "Tell the current time in another city or country.", p("place", "STRING", "City or country.", true)));
            a.put(fn("flashlight", "Turn the flashlight on or off.", p("on", "BOOLEAN", "True to turn on.", true)));
            a.put(fn("volume", "Change media volume.",
                    p("level", "INTEGER", "Volume 0-100, if the user gave a level.", false),
                    pe("change", "Relative change, if no level.", false, "up", "down", "mute", "unmute", "max")));
            a.put(fn("brightness", "Change screen brightness.",
                    p("level", "INTEGER", "Brightness 0-100, if the user gave a level.", false),
                    pe("change", "Relative change, if no level.", false, "up", "down", "auto")));
            a.put(fn("do_not_disturb", "Turn Do Not Disturb on or off.", p("on", "BOOLEAN", "True to turn on.", true)));
            a.put(fn("ringer", "Set the ringer mode.", pe("mode", "Ringer mode.", true, "normal", "vibrate", "silent")));
            a.put(fn("settings", "Open a settings page (Wi-Fi, Bluetooth and similar can't be switched directly).",
                    pe("page", "Settings page.", true, "wifi", "bluetooth", "mobile_data", "airplane", "hotspot", "location", "nfc",
                            "battery_saver", "display", "sound", "apps", "main"),
                    p("say", "STRING", "Short sentence to speak, e.g. Here are your Wi-Fi settings.", false)));
            a.put(fn("camera", "Open the camera.", pe("mode", "Camera mode.", true, "photo", "selfie", "video")));
            a.put(fn("translate", "Translate text into another language.",
                    p("text", "STRING", "Text to translate.", true), p("language", "STRING", "Target language name in English.", true),
                    p("say", "STRING", "The translation, written in Latin letters so it can be spoken.", false)));
            a.put(fn("web_search", "Look up live or local information you can't know (news, scores, prices, opening hours). The app speaks the answer.",
                    p("query", "STRING", "Search query.", true)));
            a.put(fn("battery", "Tell the battery level."));
            cached = a;
            return a;
        }

        private static JSONObject fn(String name, String description, JSONObject... params) throws JSONException {
            JSONObject f = new JSONObject().put("name", name).put("description", description);
            if (params.length > 0) {
                JSONObject props = new JSONObject();
                JSONArray required = new JSONArray();
                for (JSONObject p : params) {
                    String n = (String) p.remove("_name");
                    boolean req = (Boolean) p.remove("_required");
                    props.put(n, p);
                    if (req) required.put(n);
                }
                JSONObject schema = new JSONObject().put("type", "OBJECT").put("properties", props);
                if (required.length() > 0) schema.put("required", required);
                f.put("parameters", schema);
            }
            return f;
        }

        private static JSONObject p(String name, String type, String description, boolean required) throws JSONException {
            return new JSONObject().put("_name", name).put("_required", required).put("type", type).put("description", description);
        }

        private static JSONObject pe(String name, String description, boolean required, String... values) throws JSONException {
            JSONArray e = new JSONArray();
            for (String v : values) e.put(v);
            return p(name, "STRING", description, required).put("enum", e);
        }
    }
}
