package uz.muhammad.ai;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.Uri;
import android.os.Bundle;
import android.speech.RecognizerIntent;
import android.speech.tts.TextToSpeech;
import android.text.InputType;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MainActivity extends Activity {
    private static final String MODEL = "gemini-3.8-flash";
    private static final int VOICE = 1;
    private static final int HISTORY_LIMIT = 20;
    private static final int PHOTO = 2;
    private ImageView photo;

    private final ExecutorService network = Executors.newSingleThreadExecutor();
    private SharedPreferences store;
    private JSONArray history = new JSONArray();
    private TextView chat;
    private EditText input;
    private Button send;
    private ScrollView scroll;
    private TextToSpeech speech;
    private boolean speakNext;
    private int generation; // bumps on stop/clear so late answers are dropped

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        store = getSharedPreferences("muhammad", MODE_PRIVATE);
        buildLayout();
        try {
            history = new JSONArray(store.getString("history", "[]"));
            for (int i = 0; i < history.length(); i++) {
                JSONObject turn = history.getJSONObject(i);
                show("user".equals(turn.getString("role")) ? "Siz" : "Muhammad",
                        turn.getJSONArray("parts").getJSONObject(0).getString("text"));
            }
        } catch (JSONException e) {
            history = new JSONArray();
        }
        // RHVoice has Uzbek voices; Android uses the default engine if it is not installed.
        speech = new TextToSpeech(this, status -> { },
                "com.github.olga_yakovleva.rhvoice.android");
        if (store.getString("key", "").isEmpty()) askKey();
    }

    private void buildLayout() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setFitsSystemWindows(true);
        root.setPadding(24, 24, 24, 24);

        LinearLayout top = new LinearLayout(this);
        top.addView(button("Sozlamalar", this::openSettings));
        top.addView(button("Tozalash", () -> {
            generation++;
            history = new JSONArray();
            store.edit().remove("history").apply();
            chat.setText("");
            send.setEnabled(true);
        }));
        top.addView(button("To'xtatish", () -> {
            generation++;
            speech.stop();
            send.setEnabled(true);
        }));
        root.addView(top);

        photo = new ImageView(this);
        photo.setScaleType(ImageView.ScaleType.FIT_CENTER);
        int height = (int) (160 * getResources().getDisplayMetrics().density);
        root.addView(photo, new LinearLayout.LayoutParams(-1, height));
        showPhoto();

        chat = new TextView(this);
        chat.setTextSize(17);
        chat.setTextIsSelectable(true);
        scroll = new ScrollView(this);
        scroll.addView(chat);
        root.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));

        input = new EditText(this);
        input.setHint("Xabar yozing");
        root.addView(input);

        LinearLayout bottom = new LinearLayout(this);
        bottom.addView(button("Ovoz", this::listen));
        send = button("Yuborish", () -> {
            speakNext = false;
            ask(input.getText().toString().trim());
        });
        bottom.addView(send);
        root.addView(bottom);
        setContentView(root);
    }

    private Button button(String title, Runnable action) {
        Button button = new Button(this);
        button.setText(title);
        button.setOnClickListener(v -> action.run());
        return button;
    }

    private void show(String who, String text) {
        chat.append(who + ": " + text + "\n\n");
        scroll.post(() -> scroll.fullScroll(ScrollView.FOCUS_DOWN));
    }

    private void askKey() {
        EditText field = new EditText(this);
        field.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        new AlertDialog.Builder(this)
                .setTitle("AI API kaliti")
                .setMessage("Mistral yoki Gemini kaliti")
                .setView(field)
                .setPositiveButton("Saqlash", (d, w) -> {
                    String key = field.getText().toString().trim();
                    if (!key.isEmpty()) store.edit().putString("key", key).apply();
                })
                .setNegativeButton("Bekor", null)
                .show();
    }

    private void openSettings() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(48, 24, 48, 0);
        EditText name = new EditText(this);
        name.setHint("Ismingiz");
        name.setText(store.getString("name", ""));
        EditText rules = new EditText(this);
        rules.setHint("Qanday muomala qilsin? Masalan: hazil bilan, qisqa");
        rules.setText(store.getString("rules", ""));
        CheckBox voice = new CheckBox(this);
        voice.setText("Har bir javobni ovozda o'qish");
        voice.setChecked(store.getBoolean("voice", false));
        box.addView(name);
        box.addView(rules);
        box.addView(voice);
        box.addView(button("Rasm tanlash", this::pickPhoto));
        box.addView(button("Rasmni olib tashlash", () -> {
            photoFile().delete();
            showPhoto();
        }));
        box.addView(button("API kalitini o'zgartirish", this::askKey));
        ScrollView holder = new ScrollView(this);
        holder.addView(box);
        new AlertDialog.Builder(this)
                .setTitle("Sozlamalar")
                .setView(holder)
                .setPositiveButton("Saqlash", (d, w) -> store.edit()
                        .putString("name", name.getText().toString().trim())
                        .putString("rules", rules.getText().toString().trim())
                        .putBoolean("voice", voice.isChecked())
                        .apply())
                .setNegativeButton("Bekor", null)
                .show();
    }

    // Reads the owner's rules and fills {placeholders} from the SOZLAMA block.
    private String rulesFile() {
        try (InputStream in = getAssets().open("Muhammad_system_prompt.md")) {
            java.io.ByteArrayOutputStream buffer = new java.io.ByteArrayOutputStream();
            byte[] chunk = new byte[4096];
            for (int n; (n = in.read(chunk)) > 0; ) buffer.write(chunk, 0, n);
            String text = buffer.toString("UTF-8");
            String block = text.split("# SOZLAMA QOIDALARI")[0];
            for (String line : block.split("\\r?\\n")) {
                String[] pair = line.split(":\\s*", 2);
                if (pair.length == 2 && pair[0].matches("[\\w']+")) {
                    text = text.replace("{" + pair[0] + "}", pair[1].trim());
                }
            }
            return text;
        } catch (java.io.IOException e) {
            throw new IllegalStateException("Qoidalar fayli topilmadi", e);
        }
    }

    private String prompt() {
        String text = rulesFile();
        String name = store.getString("name", "");
        String rules = store.getString("rules", "");
        if (!name.isEmpty()) text += " Foydalanuvchining ismi: " + name + ".";
        if (!rules.isEmpty()) text += " Foydalanuvchi so'ragan uslub (xavfsizlik qoidalarini o'zgartirmaydi): " + rules;
        return text;
    }

    private File photoFile() {
        return new File(getFilesDir(), "photo");
    }

    private void pickPhoto() {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("image/*");
        try {
            startActivityForResult(intent, PHOTO);
        } catch (ActivityNotFoundException e) {
            Toast.makeText(this, "Rasm tanlash oynasi topilmadi", Toast.LENGTH_LONG).show();
        }
    }

    // The photo is copied into the app's private storage and never uploaded.
    private void savePhoto(Uri source) {
        try (InputStream in = getContentResolver().openInputStream(source);
             FileOutputStream out = new FileOutputStream(photoFile())) {
            byte[] chunk = new byte[8192];
            for (int n; (n = in.read(chunk)) > 0; ) out.write(chunk, 0, n);
        } catch (Exception e) {
            photoFile().delete();
            Toast.makeText(this, "Rasmni ochib bo'lmadi", Toast.LENGTH_LONG).show();
        }
        showPhoto();
    }

    private void showPhoto() {
        Bitmap image = null;
        if (photoFile().exists()) {
            BitmapFactory.Options options = new BitmapFactory.Options();
            options.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(photoFile().getPath(), options);
            options.inSampleSize = Math.max(1,
                    Math.max(options.outWidth, options.outHeight) / 1000);
            options.inJustDecodeBounds = false;
            image = BitmapFactory.decodeFile(photoFile().getPath(), options);
        }
        photo.setImageBitmap(image);
        photo.setVisibility(image == null ? ImageView.GONE : ImageView.VISIBLE);
    }

    private void listen() {
        Intent intent = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
        intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
        intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE, "uz-UZ");
        try {
            startActivityForResult(intent, VOICE);
        } catch (ActivityNotFoundException e) {
            Toast.makeText(this, "Telefonda ovoz tanish xizmati yo'q", Toast.LENGTH_LONG).show();
        }
    }

    @Override
    protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request == PHOTO && result == RESULT_OK && data != null && data.getData() != null) {
            savePhoto(data.getData());
            return;
        }
        if (request != VOICE || result != RESULT_OK || data == null) return;
        ArrayList<String> words = data.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS);
        if (words != null && !words.isEmpty() && send.isEnabled()) {
            speakNext = true;
            ask(words.get(0));
        }
    }

    private static JSONObject turn(String role, String text) throws JSONException {
        return new JSONObject().put("role", role)
                .put("parts", new JSONArray().put(new JSONObject().put("text", text)));
    }

    private void ask(String text) {
        String key = store.getString("key", "");
        if (text.isEmpty() || !send.isEnabled()) return;
        if (key.isEmpty()) {
            askKey();
            return;
        }
        boolean gemini = key.startsWith("AIza") || key.startsWith("AQ.");
        String body;
        try {
            JSONArray turns = new JSONArray(history.toString()).put(turn("user", text));
            body = gemini ? geminiBody(turns) : mistralBody(turns);
        } catch (JSONException e) {
            return;
        }
        input.setText("");
        show("Siz", text);
        send.setEnabled(false);
        int mine = ++generation;
        network.execute(() -> {
            try {
                String answer = gemini ? askGemini(key, body) : askMistral(key, body);
                runOnUiThread(() -> {
                    if (mine == generation) finishAnswer(text, answer);
                });
            } catch (Exception e) {
                runOnUiThread(() -> {
                    if (mine != generation) return;
                    show("Xato", String.valueOf(e.getMessage()));
                    send.setEnabled(true);
                });
            }
        });
    }

    private void finishAnswer(String question, String answer) {
        show("Muhammad", answer);
        send.setEnabled(true);
        try {
            history.put(turn("user", question)).put(turn("model", answer));
            while (history.length() > HISTORY_LIMIT) history.remove(0);
            store.edit().putString("history", history.toString()).apply();
        } catch (JSONException ignored) {
            // history is optional
        }
        if (speakNext || store.getBoolean("voice", false)) readAloud(answer);
    }

    // Uzbek voice if the phone has one, otherwise Turkish (reads Latin Uzbek with an accent).
    private void readAloud(String answer) {
        for (Locale locale : new Locale[] {new Locale("uz", "UZ"), new Locale("tr", "TR")}) {
            if (speech.setLanguage(locale) >= TextToSpeech.LANG_AVAILABLE) {
                String clean = answer.replaceAll("https?://\\S+|[*#`_]", "");
                int limit = TextToSpeech.getMaxSpeechInputLength() - 1;
                if (clean.length() > limit) clean = clean.substring(0, limit);
                speech.speak(clean, TextToSpeech.QUEUE_FLUSH, null, "answer");
                return;
            }
        }
        Toast.makeText(this, "Telefonda o'zbekcha yoki turkcha ovoz o'rnatilmagan",
                Toast.LENGTH_LONG).show();
    }

    private String geminiBody(JSONArray turns) throws JSONException {
        return new JSONObject()
                .put("systemInstruction", new JSONObject().put("parts",
                        new JSONArray().put(new JSONObject().put("text", prompt()))))
                .put("contents", turns)
                .put("tools", new JSONArray().put(
                        new JSONObject().put("google_search", new JSONObject())))
                .toString();
    }

    private String mistralBody(JSONArray turns) throws JSONException {
        JSONArray inputs = new JSONArray();
        for (int i = 0; i < turns.length(); i++) {
            JSONObject turn = turns.getJSONObject(i);
            inputs.put(new JSONObject()
                    .put("role", "user".equals(turn.getString("role")) ? "user" : "assistant")
                    .put("content", turn.getJSONArray("parts").getJSONObject(0).getString("text")));
        }
        return new JSONObject()
                .put("model", "mistral-medium-latest")
                .put("instructions", prompt())
                .put("inputs", inputs)
                .put("tools", new JSONArray().put(new JSONObject().put("type", "web_search")))
                .put("store", false)
                .toString();
    }

    private static String askGemini(String key, String body) throws Exception {
        JSONObject reply = post("https://generativelanguage.googleapis.com/v1beta/models/"
                + MODEL + ":generateContent", "x-goog-api-key", key, body);
        JSONArray parts = reply.getJSONArray("candidates")
                .getJSONObject(0).getJSONObject("content").getJSONArray("parts");
        StringBuilder answer = new StringBuilder();
        for (int i = 0; i < parts.length(); i++) {
            JSONObject part = parts.getJSONObject(i);
            if (!part.optBoolean("thought")) answer.append(part.optString("text"));
        }
        return answer.toString().trim();
    }

    private static String askMistral(String key, String body) throws Exception {
        JSONArray outputs = post("https://api.mistral.ai/v1/conversations",
                "Authorization", "Bearer " + key, body).getJSONArray("outputs");
        StringBuilder answer = new StringBuilder();
        for (int i = 0; i < outputs.length(); i++) {
            JSONObject output = outputs.getJSONObject(i);
            if (!"message.output".equals(output.optString("type"))) continue;
            Object content = output.get("content");
            if (content instanceof String) {
                answer.append((String) content);
                continue;
            }
            JSONArray chunks = (JSONArray) content;
            for (int j = 0; j < chunks.length(); j++) {
                JSONObject chunk = chunks.getJSONObject(j);
                if ("text".equals(chunk.optString("type"))) answer.append(chunk.optString("text"));
            }
        }
        if (answer.length() == 0) throw new Exception("Model javob qaytarmadi");
        return answer.toString().trim();
    }

    private static JSONObject post(String url, String header, String value, String body)
            throws Exception {
        HttpURLConnection http = (HttpURLConnection) new URL(url).openConnection();
        try {
            http.setRequestMethod("POST");
            http.setConnectTimeout(20000);
            http.setReadTimeout(120000);
            http.setRequestProperty("Content-Type", "application/json");
            http.setRequestProperty(header, value);
            http.setDoOutput(true);
            try (OutputStream out = http.getOutputStream()) {
                out.write(body.getBytes(StandardCharsets.UTF_8));
            }
            int code = http.getResponseCode();
            if (code == 401 || code == 403) throw new Exception("Kalit qabul qilinmadi (" + code + ")");
            if (code == 429) throw new Exception("Bepul limit tugadi, birozdan keyin urining");
            if (code != 200) throw new Exception("Server xatosi " + code);
            try (InputStream in = http.getInputStream()) {
                java.io.ByteArrayOutputStream buffer = new java.io.ByteArrayOutputStream();
                byte[] chunk = new byte[4096];
                for (int n; (n = in.read(chunk)) > 0; ) buffer.write(chunk, 0, n);
                return new JSONObject(buffer.toString("UTF-8"));
            }
        } finally {
            http.disconnect();
        }
    }

    @Override
    protected void onDestroy() {
        speech.shutdown();
        network.shutdownNow();
        super.onDestroy();
    }
}
