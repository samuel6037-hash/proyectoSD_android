package com.glichtroll.proyectosd;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Bundle;
import android.webkit.JavascriptInterface;
import android.webkit.MimeTypeMap;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;

import androidx.documentfile.provider.DocumentFile;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.InputStream;
import java.text.Collator;
import java.text.Normalizer;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MainActivity extends Activity {
    private static final int REQUEST_SD_DIRECTORY = 4107;
    private static final String PREFS = "proyectosd_preferences";
    private static final String PREF_TREE_URI = "sd_tree_uri";
    private static final int MAX_SEARCH_RESULTS = 500;

    private static final Map<String, Set<String>> EXTENSIONS = new HashMap<>();
    private static final Set<String> IGNORED_DIRECTORIES = new HashSet<>(Arrays.asList(
            "System Volume Information", "$RECYCLE.BIN", ".Trashes", ".Spotlight-V100"
    ));

    static {
        EXTENSIONS.put("pdf", setOf("pdf"));
        EXTENSIONS.put("imagen", setOf("jpg", "jpeg", "png", "gif", "webp", "bmp", "tif", "tiff"));
        EXTENSIONS.put("video", setOf("mp4", "webm", "mov", "m4v", "ogv", "3gp", "avi", "mkv"));
        EXTENSIONS.put("audio", setOf("mp3", "wav", "ogg", "oga", "m4a", "aac", "flac", "opus", "wma"));
    }

    private WebView webView;
    private volatile Uri treeUri;
    private final Object scanLock = new Object();
    private List<FileItem> cachedFiles = new ArrayList<>();
    private long cacheCreatedAt = 0L;
    private volatile String lastScanError = null;
    private final ExecutorService ioExecutor = Executors.newSingleThreadExecutor();

    private static Set<String> setOf(String... values) {
        return new HashSet<>(Arrays.asList(values));
    }

    @SuppressLint({"SetJavaScriptEnabled", "JavascriptInterface"})
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        SharedPreferences preferences = getSharedPreferences(PREFS, MODE_PRIVATE);
        String saved = preferences.getString(PREF_TREE_URI, null);
        if (saved != null) {
            treeUri = Uri.parse(saved);
            if (!hasPersistedReadPermission(treeUri)) {
                treeUri = null;
                preferences.edit().remove(PREF_TREE_URI).apply();
            }
        }

        webView = new WebView(this);
        webView.setBackgroundColor(0xFF10141C);
        WebSettings settings = webView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setAllowFileAccess(true);
        settings.setAllowContentAccess(true);
        settings.setMediaPlaybackRequiresUserGesture(true);
        settings.setSupportZoom(false);
        settings.setBuiltInZoomControls(false);
        settings.setDisplayZoomControls(false);
        settings.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        webView.addJavascriptInterface(new ProyectoSdBridge(), "proyectoSD");
        webView.setWebViewClient(new WebViewClient() {
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                Uri requestUri = request.getUrl();
                if ("sdmedia".equalsIgnoreCase(requestUri.getScheme())
                        && "card".equalsIgnoreCase(requestUri.getAuthority())) {
                    return interceptSdMedia(requestUri);
                }
                return super.shouldInterceptRequest(view, request);
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                super.onPageFinished(view, url);
                if (treeUri != null) {
                    view.evaluateJavascript("window.onAndroidSdSelected && window.onAndroidSdSelected();", null);
                }
            }
        });
        setContentView(webView);
        webView.loadUrl("file:///android_asset/index.html");
    }

    private boolean hasPersistedReadPermission(Uri uri) {
        for (android.content.UriPermission permission : getContentResolver().getPersistedUriPermissions()) {
            if (permission.getUri().equals(uri) && permission.isReadPermission()) return true;
        }
        return false;
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQUEST_SD_DIRECTORY) return;

        if (resultCode != RESULT_OK || data == null || data.getData() == null) {
            callJavascript("window.onAndroidSdCancelled && window.onAndroidSdCancelled();");
            return;
        }

        Uri selectedUri = data.getData();
        int grantedFlags = data.getFlags() & Intent.FLAG_GRANT_READ_URI_PERMISSION;
        try {
            getContentResolver().takePersistableUriPermission(selectedUri, grantedFlags);
        } catch (SecurityException exception) {
            Toast.makeText(this, "Android no ha permitido conservar el permiso de lectura.", Toast.LENGTH_LONG).show();
            callJavascript("window.onAndroidSdError && window.onAndroidSdError(" + JSONObject.quote(exception.getMessage()) + ");");
            return;
        }

        treeUri = selectedUri;
        getSharedPreferences(PREFS, MODE_PRIVATE).edit().putString(PREF_TREE_URI, selectedUri.toString()).apply();
        synchronized (scanLock) {
            cachedFiles = new ArrayList<>();
            cacheCreatedAt = 0L;
            lastScanError = null;
        }
        callJavascript("window.onAndroidSdSelected && window.onAndroidSdSelected();");
    }

    private void callJavascript(String script) {
        if (webView == null) return;
        runOnUiThread(() -> webView.evaluateJavascript(script, null));
    }

    private DocumentFile getRootDocument() {
        if (treeUri == null || !hasPersistedReadPermission(treeUri)) return null;
        DocumentFile root = DocumentFile.fromTreeUri(this, treeUri);
        return root != null && root.isDirectory() ? root : null;
    }

    private String getRootName() {
        DocumentFile root = getRootDocument();
        String name = root == null ? null : root.getName();
        return (name == null || name.trim().isEmpty()) ? "Carpeta seleccionada" : name;
    }

    private JSONObject buildState() throws JSONException {
        JSONObject state = new JSONObject();
        DocumentFile root = getRootDocument();
        boolean connected = root != null;
        state.put("connected", connected);
        state.put("current", JSONObject.NULL);
        state.put("candidates", new JSONArray());
        state.put("additionalCards", 0);
        state.put("error", connected ? JSONObject.NULL : (lastScanError == null ? JSONObject.NULL : lastScanError));
        state.put("message", connected ? "Carpeta de la tarjeta SD autorizada." : "Selecciona una carpeta de la tarjeta SD para empezar.");
        if (connected) {
            JSONObject current = new JSONObject();
            current.put("cardIdentity", treeUri.toString());
            current.put("label", getRootName());
            current.put("readerName", "Almacenamiento autorizado por Android");
            state.put("current", current);
        }
        return state;
    }

    private JSONArray filesToJson(List<FileItem> files) throws JSONException {
        JSONArray array = new JSONArray();
        for (FileItem item : files) {
            JSONObject json = new JSONObject();
            json.put("name", item.name);
            json.put("relativePath", item.relativePath);
            json.put("sizeBytes", item.sizeBytes);
            json.put("modifiedAt", item.modifiedAt);
            json.put("category", item.category);
            array.put(json);
        }
        return array;
    }

    private void ensureScanned() throws Exception {
        synchronized (scanLock) {
            if (treeUri == null) throw new IllegalStateException("Primero selecciona una carpeta de la tarjeta SD.");
            if (cacheCreatedAt > 0L) return;
            DocumentFile root = getRootDocument();
            if (root == null) throw new SecurityException("Se ha perdido el permiso de lectura. Selecciona de nuevo la carpeta.");

            List<FileItem> results = new ArrayList<>();
            ArrayDeque<FolderEntry> pending = new ArrayDeque<>();
            pending.push(new FolderEntry(root, ""));

            while (!pending.isEmpty()) {
                FolderEntry folder = pending.pop();
                DocumentFile[] children = folder.directory.listFiles();
                for (DocumentFile child : children) {
                    String name = child.getName();
                    if (name == null || name.trim().isEmpty()) continue;
                    String relativePath = folder.relativePath.isEmpty() ? name : folder.relativePath + "/" + name;

                    if (child.isDirectory()) {
                        if (!IGNORED_DIRECTORIES.contains(name)) {
                            pending.push(new FolderEntry(child, relativePath));
                        }
                    } else if (child.isFile()) {
                        String category = categoryForName(name);
                        if (category != null) {
                            results.add(new FileItem(name, relativePath, Math.max(0L, child.length()),
                                    Math.max(0L, child.lastModified()), category));
                        }
                    }
                }
            }

            Collator collator = Collator.getInstance(new Locale("es", "ES"));
            collator.setStrength(Collator.PRIMARY);
            results.sort((left, right) -> collator.compare(left.relativePath, right.relativePath));
            cachedFiles = results;
            cacheCreatedAt = System.currentTimeMillis();
            lastScanError = null;
        }
    }

    private String categoryForName(String name) {
        int dot = name.lastIndexOf('.');
        if (dot < 0 || dot == name.length() - 1) return null;
        String extension = name.substring(dot + 1).toLowerCase(Locale.ROOT);
        for (Map.Entry<String, Set<String>> entry : EXTENSIONS.entrySet()) {
            if (entry.getValue().contains(extension)) return entry.getKey();
        }
        return null;
    }

    private List<FileItem> copyCachedFiles() {
        synchronized (scanLock) {
            return new ArrayList<>(cachedFiles);
        }
    }

    private JSONObject errorJson(Exception exception) {
        JSONObject result = new JSONObject();
        try {
            String message = exception.getMessage();
            result.put("error", message == null || message.trim().isEmpty() ? "Error desconocido." : message);
        } catch (JSONException ignored) {
        }
        return result;
    }

    private DocumentFile findDocument(String relativePath) throws Exception {
        if (relativePath == null || relativePath.trim().isEmpty()) throw new IllegalArgumentException("Ruta vacía.");
        String normalized = relativePath.replace('\\', '/');
        if (normalized.startsWith("/") || normalized.contains("../") || normalized.equals("..")) {
            throw new SecurityException("La ruta solicitada no es válida.");
        }
        String[] parts = normalized.split("/");
        DocumentFile current = getRootDocument();
        if (current == null) throw new SecurityException("No hay una carpeta SD autorizada.");
        for (String part : parts) {
            if (part.isEmpty() || part.equals(".") || part.equals("..")) throw new SecurityException("La ruta solicitada no es válida.");
            DocumentFile next = null;
            for (DocumentFile child : current.listFiles()) {
                if (part.equals(child.getName())) {
                    next = child;
                    break;
                }
            }
            if (next == null) throw new IllegalArgumentException("El archivo ya no está disponible en la tarjeta.");
            current = next;
        }
        if (!current.isFile()) throw new IllegalArgumentException("La ruta no corresponde a un archivo.");
        return current;
    }

    private String mimeTypeFor(String name) {
        int dot = name.lastIndexOf('.');
        if (dot >= 0 && dot < name.length() - 1) {
            String mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substring(dot + 1).toLowerCase(Locale.ROOT));
            if (mime != null) return mime;
        }
        return "application/octet-stream";
    }

    private WebResourceResponse interceptSdMedia(Uri requestUri) {
        try {
            String encodedPath = requestUri.getEncodedPath();
            if (encodedPath == null || encodedPath.length() < 2) return notFoundResponse();
            String relativePath = Uri.decode(encodedPath.substring(1));
            DocumentFile file = findDocument(relativePath);
            InputStream input = getContentResolver().openInputStream(file.getUri());
            if (input == null) return notFoundResponse();
            return new WebResourceResponse(mimeTypeFor(file.getName()), null, input);
        } catch (Exception exception) {
            return notFoundResponse();
        }
    }

    private WebResourceResponse notFoundResponse() {
        return new WebResourceResponse("text/plain", "UTF-8", 404, "Not Found",
                Collections.singletonMap("Cache-Control", "no-store"),
                new java.io.ByteArrayInputStream("Archivo no disponible".getBytes(java.nio.charset.StandardCharsets.UTF_8)));
    }

    private String normalizeSearchText(String value) {
        return Normalizer.normalize(value == null ? "" : value, Normalizer.Form.NFD)
                .replaceAll("\\p{M}+", "").toLowerCase(new Locale("es", "ES"));
    }

    private void dispatchResult(String requestId, String payload) {
        if (requestId == null || !requestId.matches("[A-Za-z0-9_-]{1,48}")) return;
        String script = "window.onProyectoSdResult && window.onProyectoSdResult("
                + JSONObject.quote(requestId) + ", " + JSONObject.quote(payload) + ");";
        callJavascript(script);
    }

    private final class ProyectoSdBridge {
        @JavascriptInterface
        public void selectSdDirectory() {
            runOnUiThread(() -> {
                Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
                intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
                try {
                    startActivityForResult(intent, REQUEST_SD_DIRECTORY);
                } catch (ActivityNotFoundException exception) {
                    Toast.makeText(MainActivity.this, "Este dispositivo no ofrece un selector de carpetas compatible.", Toast.LENGTH_LONG).show();
                }
            });
        }

        @JavascriptInterface
        public String getState() {
            try {
                return buildState().toString();
            } catch (JSONException exception) {
                return errorJson(exception).toString();
            }
        }

        @JavascriptInterface
        public void getCategoryCounts(String requestId) {
            ioExecutor.execute(() -> {
                String payload;
                try {
                    ensureScanned();
                    JSONObject counts = new JSONObject();
                    for (String category : EXTENSIONS.keySet()) counts.put(category, 0);
                    for (FileItem item : copyCachedFiles()) counts.put(item.category, counts.optInt(item.category) + 1);
                    payload = counts.toString();
                } catch (Exception exception) {
                    lastScanError = exception.getMessage();
                    payload = errorJson(exception).toString();
                }
                dispatchResult(requestId, payload);
            });
        }

        @JavascriptInterface
        public void listFiles(String requestId, String category) {
            ioExecutor.execute(() -> {
                String payload;
                try {
                    if (!EXTENSIONS.containsKey(category)) throw new IllegalArgumentException("Categoría no válida.");
                    ensureScanned();
                    List<FileItem> selected = new ArrayList<>();
                    for (FileItem item : copyCachedFiles()) if (category.equals(item.category)) selected.add(item);
                    payload = filesToJson(selected).toString();
                } catch (Exception exception) {
                    payload = errorJson(exception).toString();
                }
                dispatchResult(requestId, payload);
            });
        }

        @JavascriptInterface
        public void searchFiles(String requestId, String query) {
            ioExecutor.execute(() -> {
                String payload;
                try {
                    String trimmed = query == null ? "" : query.trim();
                    if (trimmed.length() < 2) throw new IllegalArgumentException("Escribe al menos 2 caracteres para buscar.");
                    if (trimmed.length() > 120) throw new IllegalArgumentException("La búsqueda no puede superar los 120 caracteres.");
                    ensureScanned();
                    String[] terms = normalizeSearchText(trimmed).split("\\s+");
                    List<FileItem> matches = new ArrayList<>();
                    for (FileItem item : copyCachedFiles()) {
                        String haystack = normalizeSearchText(item.name + " " + item.relativePath);
                        boolean containsAll = true;
                        for (String term : terms) {
                            if (!term.isEmpty() && !haystack.contains(term)) {
                                containsAll = false;
                                break;
                            }
                        }
                        if (containsAll) matches.add(item);
                    }
                    JSONObject result = new JSONObject();
                    result.put("query", trimmed);
                    result.put("totalMatches", matches.size());
                    result.put("truncated", matches.size() > MAX_SEARCH_RESULTS);
                    if (matches.size() > MAX_SEARCH_RESULTS) matches = new ArrayList<>(matches.subList(0, MAX_SEARCH_RESULTS));
                    result.put("files", filesToJson(matches));
                    payload = result.toString();
                } catch (Exception exception) {
                    payload = errorJson(exception).toString();
                }
                dispatchResult(requestId, payload);
            });
        }

        @JavascriptInterface
        public String getMediaUrl(String relativePath) {
            try {
                String[] parts = relativePath.replace('\\', '/').split("/");
                Uri.Builder builder = new Uri.Builder().scheme("sdmedia").authority("card");
                for (String part : parts) {
                    if (part.isEmpty() || part.equals(".") || part.equals("..")) throw new SecurityException("Ruta no válida.");
                    builder.appendPath(part);
                }
                return builder.build().toString();
            } catch (Exception exception) {
                return "";
            }
        }

        @JavascriptInterface
        public void openExternal(String relativePath) {
            try {
                DocumentFile file = findDocument(relativePath);
                String mime = mimeTypeFor(file.getName());
                runOnUiThread(() -> {
                    Intent intent = new Intent(Intent.ACTION_VIEW);
                    intent.setDataAndType(file.getUri(), mime);
                    intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    try {
                        startActivity(Intent.createChooser(intent, "Abrir con"));
                    } catch (ActivityNotFoundException exception) {
                        Toast.makeText(MainActivity.this, "No hay ninguna aplicación instalada para abrir este tipo de archivo.", Toast.LENGTH_LONG).show();
                    }
                });
            } catch (Exception exception) {
                runOnUiThread(() -> Toast.makeText(MainActivity.this, exception.getMessage(), Toast.LENGTH_LONG).show());
            }
        }
    }

    private static final class FolderEntry {
        final DocumentFile directory;
        final String relativePath;

        FolderEntry(DocumentFile directory, String relativePath) {
            this.directory = directory;
            this.relativePath = relativePath;
        }
    }

    private static final class FileItem {
        final String name;
        final String relativePath;
        final long sizeBytes;
        final long modifiedAt;
        final String category;

        FileItem(String name, String relativePath, long sizeBytes, long modifiedAt, String category) {
            this.name = name;
            this.relativePath = relativePath;
            this.sizeBytes = sizeBytes;
            this.modifiedAt = modifiedAt;
            this.category = category;
        }
    }

    @Override
    protected void onDestroy() {
        ioExecutor.shutdownNow();
        if (webView != null) {
            webView.removeJavascriptInterface("proyectoSD");
            webView.destroy();
            webView = null;
        }
        super.onDestroy();
    }

    @Override
    public void onBackPressed() {
        if (webView != null && webView.canGoBack()) {
            webView.goBack();
        } else {
            super.onBackPressed();
        }
    }
}
