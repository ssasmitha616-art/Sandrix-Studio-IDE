package com.example.sandrix.config;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Minimal reader for Gradle version catalogs ({@code gradle/libs.versions.toml}).
 *
 * <p>Supports {@code [versions]}, {@code [libraries]} (string form and
 * {@code { module = "g:a", version.ref = "x" }} / {@code { group, name, version }} forms) and
 * {@code [bundles]}. It is not a full TOML parser, only what catalogs use in practice.</p>
 */
final class VersionCatalog {

    private final Map<String, Map<String, String>> versionsByCatalog = new LinkedHashMap<>();
    private final Map<String, Map<String, String>> librariesByCatalog = new LinkedHashMap<>();
    private final Map<String, Map<String, List<String>>> bundlesByCatalog = new LinkedHashMap<>();

    boolean hasCatalog(String name) {
        return librariesByCatalog.containsKey(name);
    }

    boolean isEmpty() {
        return librariesByCatalog.isEmpty();
    }

    /** Loads every {@code gradle/*.versions.toml} found under {@code rootDir}. */
    static VersionCatalog loadFrom(File rootDir) {
        VersionCatalog vc = new VersionCatalog();
        if (rootDir == null) return vc;
        File gradleDir = new File(rootDir, "gradle");
        File[] files = gradleDir.listFiles();
        if (files == null) return vc;
        for (File f : files) {
            String n = f.getName();
            if (f.isFile() && n.endsWith(".versions.toml")) {
                String catalogName = n.substring(0, n.length() - ".versions.toml".length());
                try {
                    vc.parse(catalogName, readAll(f));
                } catch (IOException ignored) {
                    // unreadable catalog: dependencies that use it will produce warnings
                }
            }
        }
        return vc;
    }

    void parse(String catalog, String toml) {
        Map<String, String> versions = new LinkedHashMap<>();
        Map<String, String> libs = new LinkedHashMap<>();
        Map<String, List<String>> bundles = new LinkedHashMap<>();
        Map<String, String> rawLibs = new LinkedHashMap<>();
        String section = "";
        String[] lines = toml.split("\\r?\\n");
        StringBuilder pending = null;
        for (String raw : lines) {
            String line = stripComment(raw).trim();
            if (pending != null) {
                pending.append(' ').append(line);
                if (balanced(pending.toString())) {
                    handleEntry(section, pending.toString(), versions, rawLibs, bundles);
                    pending = null;
                }
                continue;
            }
            if (line.isEmpty()) continue;
            if (line.startsWith("[") && line.endsWith("]") && !line.contains("=")) {
                section = line.substring(1, line.length() - 1).trim().toLowerCase(Locale.ROOT);
                continue;
            }
            if (!balanced(line)) {
                pending = new StringBuilder(line);
                continue;
            }
            handleEntry(section, line, versions, rawLibs, bundles);
        }
        // resolve library entries now that all versions are known
        for (Map.Entry<String, String> e : rawLibs.entrySet()) {
            String coord = resolveLibrary(e.getValue(), versions);
            if (coord != null) libs.put(normalize(e.getKey()), coord);
        }
        Map<String, List<String>> normBundles = new LinkedHashMap<>();
        for (Map.Entry<String, List<String>> e : bundles.entrySet()) {
            List<String> members = new ArrayList<>();
            for (String m : e.getValue()) members.add(normalize(m));
            normBundles.put(normalize(e.getKey()), members);
        }
        Map<String, String> normVersions = new LinkedHashMap<>();
        for (Map.Entry<String, String> e : versions.entrySet()) normVersions.put(normalize(e.getKey()), e.getValue());
        versionsByCatalog.put(catalog, normVersions);
        librariesByCatalog.put(catalog, libs);
        bundlesByCatalog.put(catalog, normBundles);
    }

    /**
     * Resolves a {@code libs.a.b.c} accessor chain. Returns a coordinate String, a List of
     * coordinates for bundles, a version String for {@code libs.versions.x}, or null.
     */
    Object resolve(String catalog, List<String> segments) {
        if (segments.isEmpty()) return null;
        Map<String, String> libs = librariesByCatalog.get(catalog);
        if (libs == null) return null;
        String first = segments.get(0);
        if (first.equals("versions") && segments.size() > 1) {
            String key = GradleScript.join(trimAccessors(segments.subList(1, segments.size())), ".");
            Map<String, String> v = versionsByCatalog.get(catalog);
            return v == null ? null : v.get(key);
        }
        if (first.equals("bundles") && segments.size() > 1) {
            String key = GradleScript.join(trimAccessors(segments.subList(1, segments.size())), ".");
            Map<String, List<String>> b = bundlesByCatalog.get(catalog);
            if (b == null || !b.containsKey(key)) return null;
            List<String> out = new ArrayList<>();
            for (String member : b.get(key)) {
                String c = libs.get(member);
                if (c != null) out.add(c);
            }
            return out;
        }
        if (first.equals("plugins")) return null;
        String key = GradleScript.join(trimAccessors(segments), ".");
        return libs.get(key);
    }

    private static List<String> trimAccessors(List<String> segs) {
        List<String> out = new ArrayList<>(segs);
        while (!out.isEmpty()) {
            String last = out.get(out.size() - 1);
            if (last.equals("get") || last.equals("asProvider") || last.equals("orNull")) out.remove(out.size() - 1);
            else break;
        }
        return out;
    }

    // ---- parsing helpers -----------------------------------------------------------------

    private static void handleEntry(String section, String line, Map<String, String> versions,
                                    Map<String, String> libs, Map<String, List<String>> bundles) {
        int eq = line.indexOf('=');
        if (eq <= 0) return;
        String key = unquote(line.substring(0, eq).trim());
        String value = line.substring(eq + 1).trim();
        switch (section) {
            case "versions":
                if (value.startsWith("{")) {
                    String v = field(value, "strictly");
                    if (v == null) v = field(value, "require");
                    if (v == null) v = field(value, "prefer");
                    if (v != null) versions.put(key, v);
                } else {
                    versions.put(key, unquote(value));
                }
                break;
            case "libraries":
                libs.put(key, value);
                break;
            case "bundles": {
                List<String> members = new ArrayList<>();
                int a = value.indexOf('[');
                int b = value.lastIndexOf(']');
                if (a >= 0 && b > a) {
                    for (String part : value.substring(a + 1, b).split(",")) {
                        String m = unquote(part.trim());
                        if (!m.isEmpty()) members.add(m);
                    }
                }
                bundles.put(key, members);
                break;
            }
            default:
                break;
        }
    }

    private static String resolveLibrary(String value, Map<String, String> versions) {
        value = value.trim();
        if (value.startsWith("\"") || value.startsWith("'")) return unquote(value);
        if (!value.startsWith("{")) return null;
        String module = field(value, "module");
        String group = field(value, "group");
        String name = field(value, "name");
        if (module == null && group != null && name != null) module = group + ":" + name;
        if (module == null) return null;
        String version = field(value, "version");
        if (version == null) version = field(value, "version.ref") != null
                ? versions.get(field(value, "version.ref")) : null;
        if (version == null) {
            String ref = refOf(value);
            if (ref != null) version = versions.get(ref);
        }
        if (version == null) {
            String inline = inlineVersionTable(value);
            if (inline != null) version = inline;
        }
        return version == null ? module : module + ":" + version;
    }

    /** version = { strictly = "1.2" } / { require = "1.2" } / { prefer = "1.2" } */
    private static String inlineVersionTable(String value) {
        int i = value.indexOf("version");
        if (i < 0) return null;
        int open = value.indexOf('{', i + 7);
        if (open < 0) return null;
        int close = value.indexOf('}', open);
        if (close < 0) return null;
        String inner = "{" + value.substring(open + 1, close) + "}";
        String v = field(inner, "strictly");
        if (v == null) v = field(inner, "require");
        if (v == null) v = field(inner, "prefer");
        return v;
    }

    private static String refOf(String value) {
        int i = value.indexOf("version.ref");
        if (i < 0) {
            i = value.indexOf("ref");
            if (i < 0) return null;
        }
        int eq = value.indexOf('=', i);
        if (eq < 0) return null;
        return firstQuoted(value, eq + 1);
    }

    /** Returns the quoted value for {@code key = "..."} inside an inline table, or null. */
    private static String field(String table, String key) {
        int from = 0;
        while (true) {
            int i = table.indexOf(key, from);
            if (i < 0) return null;
            boolean startOk = i == 0 || !Character.isJavaIdentifierPart(table.charAt(i - 1)) && table.charAt(i - 1) != '.';
            int after = i + key.length();
            while (after < table.length() && table.charAt(after) == ' ') after++;
            if (startOk && after < table.length() && table.charAt(after) == '=') {
                return firstQuoted(table, after + 1);
            }
            from = i + key.length();
        }
    }

    private static String firstQuoted(String s, int from) {
        int i = from;
        while (i < s.length() && s.charAt(i) == ' ') i++;
        if (i >= s.length()) return null;
        char q = s.charAt(i);
        if (q != '"' && q != '\'') return null;
        int end = s.indexOf(q, i + 1);
        return end < 0 ? null : s.substring(i + 1, end);
    }

    private static String normalize(String alias) {
        return alias.replace('-', '.').replace('_', '.');
    }

    private static String unquote(String s) {
        s = s.trim();
        if (s.length() >= 2 && (s.charAt(0) == '"' || s.charAt(0) == '\'') && s.charAt(s.length() - 1) == s.charAt(0)) {
            return s.substring(1, s.length() - 1);
        }
        return s;
    }

    private static boolean balanced(String s) {
        int d = 0;
        boolean q = false;
        char qc = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (q) { if (c == qc) q = false; continue; }
            if (c == '"' || c == '\'') { q = true; qc = c; }
            else if (c == '{' || c == '[') d++;
            else if (c == '}' || c == ']') d--;
        }
        return d <= 0;
    }

    private static String stripComment(String line) {
        boolean q = false;
        char qc = 0;
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (q) { if (c == qc) q = false; continue; }
            if (c == '"' || c == '\'') { q = true; qc = c; }
            else if (c == '#') return line.substring(0, i);
        }
        return line;
    }

    private static String readAll(File f) throws IOException {
        StringBuilder sb = new StringBuilder();
        try (BufferedReader r = new BufferedReader(new InputStreamReader(new FileInputStream(f), StandardCharsets.UTF_8))) {
            String line;
            while ((line = r.readLine()) != null) sb.append(line).append('\n');
        }
        return sb.toString();
    }
}
