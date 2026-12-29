package com.pha.studio;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ResolveInfo;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.provider.Settings;
import android.webkit.JavascriptInterface;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

public class MainActivity extends Activity {

    private static final String APP_BUILD = "3";

    private static final String DEFAULT_ENDPOINT = "https://api.openai.com/v1/chat/completions";
    private static final String DEFAULT_MODEL = "gpt-4o-mini";

    private static final Pattern DIR_RX =
            Pattern.compile("auto[_-]?exec|automation|auto[_-]?run", Pattern.CASE_INSENSITIVE);

    private static final Pattern APP_RX = Pattern.compile(
            "arceus|delta|codex|fluxus|hydrogen|trigon|krnl|xeno|vee|solara|wave|atlas|apple|executor|exploit",
            Pattern.CASE_INSENSITIVE);

    private WebView web;
    private final ExecutorService pool = Executors.newCachedThreadPool();
    private Boolean rootState = null;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        web = new WebView(this);
        web.getSettings().setJavaScriptEnabled(true);
        web.getSettings().setDomStorageEnabled(true);
        web.getSettings().setAllowFileAccess(true);
        web.setWebViewClient(new WebViewClient());

        setContentView(web);
        web.addJavascriptInterface(new Bridge(), "Pha");
        web.loadUrl("file:///android_asset/index.html");
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        pool.shutdownNow();
    }

    // ---- bridge ------------------------------------------------------------

    class Bridge {
        @JavascriptInterface
        public void post(final String id, final String method, final String args) {
            pool.execute(new Runnable() {
                @Override
                public void run() {
                    boolean ok = true;
                    String out;

                    try {
                        String raw = (args == null || args.trim().isEmpty()) ? "{}" : args;
                        out = handle(method, new JSONObject(raw));
                    } catch (Throwable t) {
                        ok = false;
                        out = err(String.valueOf(t.getMessage()));
                    }

                    final String js = "window.__phaDone("
                            + JSONObject.quote(id) + ","
                            + ok + ","
                            + JSONObject.quote(out) + ")";

                    runOnUiThread(new Runnable() {
                        @Override
                        public void run() {
                            try {
                                web.evaluateJavascript(js, null);
                            } catch (Throwable ignored) {
                            }
                        }
                    });
                }
            });
        }
    }

    private String err(String msg) {
        try {
            return new JSONObject().put("error", msg).toString();
        } catch (Throwable t) {
            return "{\"error\":\"json\"}";
        }
    }

    private String handle(String method, JSONObject a) throws Exception {
        if ("info".equals(method)) return infoJson();
        if ("root".equals(method)) return rootJson(a.optBoolean("force", false));
        if ("ai".equals(method)) return aiJson(a);
        if ("scan".equals(method)) return new JSONObject().put("paths", new JSONArray(scanPaths())).toString();
        if ("apps".equals(method)) return appsJson();
        if ("save".equals(method)) return saveJson(a);
        if ("scripts".equals(method)) return scriptsJson();
        if ("load".equals(method)) return loadJson(a);
        if ("remove".equals(method)) return removeJson(a);
        if ("write".equals(method)) return writeJson(a);

        if ("clip".equals(method)) {
            ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            cm.setPrimaryClip(ClipData.newPlainText("pha", a.optString("text")));
            return "{}";
        }

        if ("storage".equals(method)) {
            openStorageSettings();
            return "{}";
        }

        if ("launch".equals(method)) return launchJson(a.optString("pkg"));
        if ("prefs".equals(method)) return prefsJson();
        if ("set".equals(method)) return setPrefs(a);

        return err("unknown method: " + method);
    }

    // ---- shell -------------------------------------------------------------

    private String sh(String cmd, boolean root) {
        String[] argv = root
                ? new String[]{"su", "-c", cmd}
                : new String[]{"sh", "-c", cmd};

        try {
            final Process p = new ProcessBuilder(argv).redirectErrorStream(true).start();
            final StringBuilder sb = new StringBuilder();

            Thread reader = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        BufferedReader br = new BufferedReader(
                                new InputStreamReader(p.getInputStream()));
                        String line;
                        while ((line = br.readLine()) != null) {
                            sb.append(line).append('\n');
                        }
                    } catch (Throwable ignored) {
                    }
                }
            });

            reader.start();

            if (!p.waitFor(8000, TimeUnit.MILLISECONDS)) p.destroy();
            reader.join(500);

            return sb.toString().trim();
        } catch (Throwable t) {
            return "error: " + t.getMessage();
        }
    }

    // ---- root --------------------------------------------------------------

    // `su -c id` pertama memicu dialog izin Magisk. Hasilnya di-cache supaya
    // tidak meminta izin berulang kali.
    private boolean checkRoot(boolean force) {
        Boolean cached = rootState;
        if (!force && cached != null) return cached.booleanValue();

        boolean ok = sh("id", true).contains("uid=0");
        rootState = Boolean.valueOf(ok);
        return ok;
    }

    private String rootJson(boolean force) throws Exception {
        String out = sh("id", true);
        boolean ok = out.contains("uid=0");
        rootState = Boolean.valueOf(ok);
        return new JSONObject().put("root", ok).put("id", out).toString();
    }

    // ---- info --------------------------------------------------------------

    private boolean storageGranted() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            return Environment.isExternalStorageManager();
        }
        return true;
    }

    private void openStorageSettings() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return;

        try {
            Intent i = new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION);
            i.setData(Uri.parse("package:" + getPackageName()));
            startActivity(i);
        } catch (Throwable t) {
            try {
                startActivity(new Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION));
            } catch (Throwable ignored) {
            }
        }
    }

    private String infoJson() throws Exception {
        return new JSONObject()
                .put("build", APP_BUILD)
                .put("android", Build.VERSION.RELEASE)
                .put("sdk", Build.VERSION.SDK_INT)
                .put("model", Build.MODEL)
                .put("root", checkRoot(false))
                .put("storage", storageGranted())
                .put("scripts", scriptsDir().getAbsolutePath())
                .toString();
    }

    // ---- folders -----------------------------------------------------------

    private List<String> roots() {
        List<String> out = new ArrayList<String>();
        out.add(Environment.getExternalStorageDirectory().getAbsolutePath());
        out.add("/storage/emulated/0");
        return out;
    }

    private void scanDirJava(File rootDir, Set<String> out) {
        File[] kids = null;
        try {
            kids = rootDir.listFiles();
        } catch (Throwable ignored) {
        }

        if (kids == null) return;

        for (File d : kids) {
            if (!d.isDirectory()) continue;
            String dn = d.getName();

            if (DIR_RX.matcher(dn).find()) out.add(d.getAbsolutePath());

            if (APP_RX.matcher(dn).find()) {
                out.add(d.getAbsolutePath());

                File[] inner = null;
                try {
                    inner = d.listFiles();
                } catch (Throwable ignored) {
                }

                if (inner == null) continue;

                for (File c : inner) {
                    if (!c.isDirectory()) continue;
                    String cn = c.getName();

                    if (DIR_RX.matcher(cn).find() || cn.equalsIgnoreCase("scripts")) {
                        out.add(c.getAbsolutePath());
                    }
                }
            }
        }
    }

    // Cadangan kalau izin storage belum aktif: baca daftar folder lewat su.
    private void scanDirRoot(Set<String> out) {
        String base = "/sdcard";

        String listing = sh("ls -1 '" + base + "' 2>/dev/null", true);
        if (listing == null || listing.isEmpty() || listing.startsWith("error:")) return;

        String[] lines = listing.split("\n");

        for (String raw : lines) {
            String name = raw.trim();
            if (name.isEmpty()) continue;

            if (DIR_RX.matcher(name).find()) {
                out.add(base + "/" + name);
            }
        }

        for (String raw : lines) {
            String name = raw.trim();
            if (name.isEmpty()) continue;
            if (!APP_RX.matcher(name).find()) continue;

            out.add(base + "/" + name);

            String inner = sh("ls -1 '" + base + "/" + name + "' 2>/dev/null", true);
            if (inner == null || inner.isEmpty() || inner.startsWith("error:")) continue;

            String[] kids = inner.split("\n");
            for (String k : kids) {
                String kname = k.trim();
                if (kname.isEmpty()) continue;

                if (DIR_RX.matcher(kname).find() || kname.equalsIgnoreCase("scripts")) {
                    out.add(base + "/" + name + "/" + kname);
                }
            }
        }
    }

    private List<String> scanPaths() {
        Set<String> out = new LinkedHashSet<String>();

        for (String r : roots()) {
            scanDirJava(new File(r), out);
        }

        if (out.isEmpty()) {
            scanDirRoot(out);
        }

        return new ArrayList<String>(out);
    }

    // ---- apps --------------------------------------------------------------

    // Semua aplikasi dikembalikan; kandidat executor diletakkan di depan supaya
    // dropdown tidak pernah kosong walaupun nama executornya tidak cocok pola.
    private String appsJson() throws Exception {
        JSONArray arr = new JSONArray();

        Intent mainIntent = new Intent(Intent.ACTION_MAIN);
        mainIntent.addCategory(Intent.CATEGORY_LAUNCHER);

        List<ResolveInfo> list = getPackageManager().queryIntentActivities(mainIntent, 0);

        Set<String> seen = new LinkedHashSet<String>();
        List<JSONObject> matched = new ArrayList<JSONObject>();
        List<JSONObject> rest = new ArrayList<JSONObject>();

        for (ResolveInfo ri : list) {
            if (ri == null || ri.activityInfo == null) continue;

            String pkg = ri.activityInfo.packageName;
            if (pkg == null || pkg.equals(getPackageName())) continue;
            if (seen.contains(pkg)) continue;
            seen.add(pkg);

            String label;
            try {
                CharSequence cs = ri.loadLabel(getPackageManager());
                label = (cs == null) ? pkg : cs.toString();
            } catch (Throwable t) {
                label = pkg;
            }

            JSONObject row = new JSONObject();
            row.put("pkg", pkg);
            row.put("label", label);

            String lowLabel = label.toLowerCase(Locale.US);
            String lowPkg = pkg.toLowerCase(Locale.US);

            boolean hit = APP_RX.matcher(label).find()
                    || APP_RX.matcher(pkg).find()
                    || lowLabel.contains("exec")
                    || lowLabel.contains("exploit")
                    || lowPkg.contains("exec");

            if (hit) {
                matched.add(row);
            } else if (rest.size() < 200) {
                rest.add(row);
            }
        }

        for (JSONObject o : matched) arr.put(o);
        for (JSONObject o : rest) arr.put(o);

        return new JSONObject().put("apps", arr).toString();
    }

    // Tiga tingkat: intent biasa, monkey lewat root, monkey tanpa root.
    private String launchJson(String pkg) throws Exception {
        if (pkg == null || pkg.trim().isEmpty()) return err("package kosong");

        String target = pkg.trim();

        Intent i = getPackageManager().getLaunchIntentForPackage(target);

        if (i != null) {
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            try {
                startActivity(i);
                return new JSONObject().put("ok", true).put("via", "intent").toString();
            } catch (Throwable t) {
                // lanjut ke monkey
            }
        }

        String cmd = "monkey -p '" + target + "' -c android.intent.category.LAUNCHER 1";

        String outRoot = sh(cmd, true);
        if (outRoot.toLowerCase(Locale.US).contains("events injected")) {
            return new JSONObject().put("ok", true).put("via", "monkey-root").toString();
        }

        String outUser = sh(cmd, false);
        if (outUser.toLowerCase(Locale.US).contains("events injected")) {
            return new JSONObject().put("ok", true).put("via", "monkey").toString();
        }

        String detail = (outRoot == null || outRoot.isEmpty()) ? outUser : outRoot;

        return err("tidak bisa membuka " + target + " :: "
                + detail.substring(0, Math.min(160, detail.length())));
    }

    // ---- scripts -----------------------------------------------------------

    private File scriptsDir() {
        File d = new File(getFilesDir(), "scripts");
        if (!d.exists()) d.mkdirs();
        return d;
    }

    private String safeName(String s) {
        String base = (s == null) ? "" : s.trim();
        if (base.isEmpty()) base = "script";
        base = base.replaceAll("[^A-Za-z0-9_.-]", "_");
        if (!base.toLowerCase(Locale.US).endsWith(".lua")) base = base + ".lua";
        return base;
    }

    private void writeText(File f, String text) throws Exception {
        FileOutputStream fos = new FileOutputStream(f);
        try {
            fos.write(text.getBytes(StandardCharsets.UTF_8));
        } finally {
            fos.close();
        }
    }

    private String readText(File f) throws Exception {
        FileInputStream fis = new FileInputStream(f);
        try {
            byte[] buf = new byte[(int) f.length()];
            int read = 0;
            while (read < buf.length) {
                int n = fis.read(buf, read, buf.length - read);
                if (n < 0) break;
                read += n;
            }
            return new String(buf, 0, read, StandardCharsets.UTF_8);
        } finally {
            fis.close();
        }
    }

    private String saveJson(JSONObject a) throws Exception {
        File f = new File(scriptsDir(), safeName(a.optString("name")));
        writeText(f, a.optString("code"));
        return new JSONObject().put("path", f.getAbsolutePath()).toString();
    }

    private String scriptsJson() throws Exception {
        JSONArray arr = new JSONArray();
        File[] files = scriptsDir().listFiles();

        if (files != null) {
            for (File f : files) {
                arr.put(f.getName());
            }
        }

        return new JSONObject()
                .put("names", arr)
                .put("dir", scriptsDir().getAbsolutePath())
                .toString();
    }

    private String loadJson(JSONObject a) throws Exception {
        File f = new File(scriptsDir(), safeName(a.optString("name")));
        if (!f.exists()) return err("tidak ada: " + f.getName());
        return new JSONObject().put("code", readText(f)).toString();
    }

    private String removeJson(JSONObject a) throws Exception {
        File f = new File(scriptsDir(), safeName(a.optString("name")));
        boolean ok = f.exists() && f.delete();
        return new JSONObject().put("ok", ok).toString();
    }

    private String writeJson(JSONObject a) throws Exception {
        String dir = a.optString("dir");

        if (dir.isEmpty()) return err("folder belum dipilih");

        File d = new File(dir);
        if (!d.exists() || !d.isDirectory()) return err("folder tidak ada: " + dir);

        String name = safeName(a.optString("name"));
        String code = a.optString("code");
        File f = new File(d, name);

        try {
            writeText(f, code);
            return new JSONObject().put("path", f.getAbsolutePath()).toString();
        } catch (Throwable t) {
            // Scoped Storage menolak tulis biasa di sebagian folder: lewat root
            try {
                File tmp = new File(scriptsDir(), name);
                writeText(tmp, code);

                String out = sh("cp -f '" + tmp.getAbsolutePath() + "' '"
                        + f.getAbsolutePath() + "' && chmod 644 '"
                        + f.getAbsolutePath() + "'", true);

                if (f.exists()) {
                    return new JSONObject()
                            .put("path", f.getAbsolutePath())
                            .put("via", "root")
                            .toString();
                }

                return err("gagal menulis: " + t.getMessage() + "; root: " + out);
            } catch (Throwable t2) {
                return err("gagal: " + t2.getMessage());
            }
        }
    }

    // ---- prefs -------------------------------------------------------------

    private String prefsJson() throws Exception {
        SharedPreferences sp = getSharedPreferences("pha", MODE_PRIVATE);

        return new JSONObject()
                .put("endpoint", sp.getString("endpoint", DEFAULT_ENDPOINT))
                .put("model", sp.getString("model", DEFAULT_MODEL))
                .put("hasKey", !sp.getString("key", "").isEmpty())
                .toString();
    }

    private String setPrefs(JSONObject a) throws Exception {
        SharedPreferences.Editor ed = getSharedPreferences("pha", MODE_PRIVATE).edit();

        if (a.has("endpoint")) ed.putString("endpoint", a.optString("endpoint").trim());
        if (a.has("model")) ed.putString("model", a.optString("model").trim());
        if (a.has("key")) ed.putString("key", a.optString("key").trim());

        ed.apply();
        return "{}";
    }

    // ---- ai ----------------------------------------------------------------

    private String aiJson(JSONObject a) throws Exception {
        SharedPreferences sp = getSharedPreferences("pha", MODE_PRIVATE);

        String key = sp.getString("key", "");
        String endpoint = sp.getString("endpoint", DEFAULT_ENDPOINT);
        String model = sp.getString("model", DEFAULT_MODEL);

        if (key == null || key.trim().isEmpty()) {
            return err("API key belum diisi - buka tab Setting");
        }

        JSONArray messages = a.optJSONArray("messages");
        if (messages == null) messages = new JSONArray();

        JSONObject body = new JSONObject()
                .put("model", model)
                .put("messages", messages)
                .put("temperature", 0.2);

        try {
            HttpURLConnection conn = (HttpURLConnection) new URL(endpoint).openConnection();
            conn.setRequestMethod("POST");
            conn.setConnectTimeout(20000);
            conn.setReadTimeout(90000);
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/json");
            conn.setRequestProperty("Authorization", "Bearer " + key);

            byte[] payload = body.toString().getBytes(StandardCharsets.UTF_8);
            OutputStream os = conn.getOutputStream();
            try {
                os.write(payload);
            } finally {
                os.close();
            }

            int code = conn.getResponseCode();
            InputStream is = (code >= 200 && code < 300)
                    ? conn.getInputStream()
                    : conn.getErrorStream();

            StringBuilder sb = new StringBuilder();
            if (is != null) {
                BufferedReader br = new BufferedReader(new InputStreamReader(is));
                String line;
                while ((line = br.readLine()) != null) sb.append(line);
                br.close();
            }

            String text = sb.toString();

            if (code < 200 || code >= 300) {
                return err("HTTP " + code + ": "
                        + text.substring(0, Math.min(400, text.length())));
            }

            JSONObject json = new JSONObject(text);
            JSONArray choices = json.optJSONArray("choices");

            if (choices == null || choices.length() == 0) {
                return err("respon kosong: "
                        + text.substring(0, Math.min(200, text.length())));
            }

            String content = "";
            JSONObject msg = choices.getJSONObject(0).optJSONObject("message");
            if (msg != null) content = msg.optString("content", "");

            return new JSONObject().put("content", content).toString();
        } catch (Throwable t) {
            return err("request gagal: " + t.getMessage());
        }
    }
}
