package com.example.sandrix.config;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * A small, dependency-free reader for the subset of Groovy / Kotlin DSL that real-world
 * {@code build.gradle}, {@code build.gradle.kts}, {@code settings.gradle} and {@code build.sd}
 * files use. It has three layers:
 *
 * <ol>
 *   <li>{@link #lex(String, boolean)} - comment/string aware tokenizer with line numbers.</li>
 *   <li>{@link #parseTree(List, List)} - groups tokens into statements and nested blocks
 *       ({@code android { ... }}, {@code if (...) { } else { }}, {@code class X { }}).</li>
 *   <li>{@link Evaluator} - evaluates expressions such as
 *       {@code Integer.parseInt((project.findProperty('x') ?: '1').toString())} against the
 *       project properties, {@code def}/{@code ext} variables, environment and version catalog.</li>
 * </ol>
 *
 * <p>Everything is best effort: an expression that cannot be understood evaluates to
 * {@link #UNKNOWN} instead of throwing, so one exotic line never aborts the whole parse.</p>
 *
 * <p>Only Java 8 / Android API 24 library calls are used on purpose, because this class runs
 * inside the IDE on the phone.</p>
 */
final class GradleScript {

    /** Marker for "could not be evaluated statically". */
    static final Object UNKNOWN = new Object() {
        @Override public String toString() { return "<unknown>"; }
    };

    private GradleScript() {}

    // =====================================================================================
    // Tokens
    // =====================================================================================

    enum TokType { IDENT, NUM, STR, OP, EOF }

    static final class Tok {
        final TokType type;
        /** IDENT/OP/NUM: source text. STR: raw body between the quotes (escapes unresolved). */
        final String text;
        /** STR only: true for "..." and """...""" (supports ${} interpolation). */
        final boolean interpolating;
        final int line;
        /** True if a line break separates this token from the previous one. */
        final boolean nlBefore;

        Tok(TokType type, String text, boolean interpolating, int line, boolean nlBefore) {
            this.type = type;
            this.text = text;
            this.interpolating = interpolating;
            this.line = line;
            this.nlBefore = nlBefore;
        }

        boolean isOp(String s) { return type == TokType.OP && text.equals(s); }
        boolean isIdent(String s) { return type == TokType.IDENT && text.equals(s); }

        @Override public String toString() { return type == TokType.STR ? "\"" + text + "\"" : text; }
    }

    private static final String[] OPS3 = {"===", "!==", "<<=", ">>=", "?.=", "..<"};
    private static final String[] OPS2 = {"?.", "?:", "==", "!=", "<=", ">=", "&&", "||", "+=", "-=",
            "*=", "/=", "%=", "->", "..", "::", "<<", ">>", "++", "--", "*."};

    /**
     * Tokenizes a script. Comments are dropped here (string aware). {@code hashComments}
     * enables {@code # ...} line comments, which classic {@code build.sd} files use.
     */
    static List<Tok> lex(String src, boolean hashComments) {
        List<Tok> out = new ArrayList<>();
        int n = src.length();
        int i = 0;
        int line = 1;
        boolean nl = false;
        while (i < n) {
            char c = src.charAt(i);
            if (c == '\n') { line++; nl = true; i++; continue; }
            if (c == ' ' || c == '\t' || c == '\r' || c == '\f' || c == '\u00A0' || c == '\uFEFF') { i++; continue; }
            if (c == '/' && i + 1 < n && src.charAt(i + 1) == '/') {
                while (i < n && src.charAt(i) != '\n') i++;
                continue;
            }
            if (c == '/' && i + 1 < n && src.charAt(i + 1) == '*') {
                i += 2;
                while (i < n && !(src.charAt(i) == '*' && i + 1 < n && src.charAt(i + 1) == '/')) {
                    if (src.charAt(i) == '\n') { line++; nl = true; }
                    i++;
                }
                i += 2;
                continue;
            }
            if (c == '#' && hashComments) {
                while (i < n && src.charAt(i) != '\n') i++;
                continue;
            }
            if (c == '#' && i == 0 && i + 1 < n && src.charAt(i + 1) == '!') { // shebang
                while (i < n && src.charAt(i) != '\n') i++;
                continue;
            }
            if (c == '"' || c == '\'') {
                boolean triple = i + 2 < n && src.charAt(i + 1) == c && src.charAt(i + 2) == c;
                int startLine = line;
                StringBuilder body = new StringBuilder();
                if (triple) {
                    i += 3;
                    while (i < n && !(src.charAt(i) == c && i + 2 < n
                            && src.charAt(i + 1) == c && src.charAt(i + 2) == c)) {
                        char d = src.charAt(i);
                        if (d == '\\' && i + 1 < n) { body.append(d).append(src.charAt(i + 1)); i += 2; continue; }
                        if (d == '\n') line++;
                        body.append(d);
                        i++;
                    }
                    i += 3;
                } else {
                    i++;
                    int braceDepth = 0;
                    while (i < n) {
                        char d = src.charAt(i);
                        if (d == '\\' && i + 1 < n) { body.append(d).append(src.charAt(i + 1)); i += 2; continue; }
                        if (c == '"' && d == '$' && i + 1 < n && src.charAt(i + 1) == '{') {
                            braceDepth++; body.append("${"); i += 2; continue;
                        }
                        if (braceDepth > 0) {
                            if (d == '{') braceDepth++;
                            if (d == '}') braceDepth--;
                            body.append(d); i++; continue;
                        }
                        if (d == c || d == '\n') break;
                        body.append(d);
                        i++;
                    }
                    i++; // closing quote
                }
                out.add(new Tok(TokType.STR, body.toString(), c == '"', startLine, nl));
                nl = false;
                continue;
            }
            if (Character.isDigit(c)) {
                int s = i;
                if (c == '0' && i + 1 < n && (src.charAt(i + 1) == 'x' || src.charAt(i + 1) == 'X')) {
                    i += 2;
                    while (i < n && (Character.digit(src.charAt(i), 16) >= 0 || src.charAt(i) == '_')) i++;
                } else {
                    while (i < n && (Character.isDigit(src.charAt(i)) || src.charAt(i) == '_')) i++;
                    if (i + 1 < n && src.charAt(i) == '.' && Character.isDigit(src.charAt(i + 1))) {
                        i++;
                        while (i < n && (Character.isDigit(src.charAt(i)) || src.charAt(i) == '_')) i++;
                    }
                }
                if (i < n && "LlFfDdGg".indexOf(src.charAt(i)) >= 0) i++;
                out.add(new Tok(TokType.NUM, src.substring(s, i), false, line, nl));
                nl = false;
                continue;
            }
            if (Character.isJavaIdentifierStart(c)) {
                int s = i;
                while (i < n && Character.isJavaIdentifierPart(src.charAt(i))) i++;
                out.add(new Tok(TokType.IDENT, src.substring(s, i), false, line, nl));
                nl = false;
                continue;
            }
            if (c == '`') { // Kotlin backtick identifier
                int s = ++i;
                while (i < n && src.charAt(i) != '`') i++;
                out.add(new Tok(TokType.IDENT, src.substring(s, Math.min(i, n)), false, line, nl));
                i++;
                nl = false;
                continue;
            }
            String op = null;
            for (String o : OPS3) if (src.startsWith(o, i)) { op = o; break; }
            if (op == null) for (String o : OPS2) if (src.startsWith(o, i)) { op = o; break; }
            if (op == null) op = String.valueOf(c);
            out.add(new Tok(TokType.OP, op, false, line, nl));
            nl = false;
            i += op.length();
        }
        return out;
    }

    // =====================================================================================
    // Statement tree
    // =====================================================================================

    /** One statement, optionally followed by a {@code { ... }} block. */
    static final class Node {
        final List<Tok> head;
        final int line;
        int endLine;
        boolean hasBlock;
        List<Node> body = Collections.emptyList();
        /** For {@code if}: the {@code else if}/{@code else} continuation (else-if is a Node with head "if ..."). */
        Node elseNode;

        Node(List<Tok> head, int line) {
            this.head = head;
            this.line = line;
            this.endLine = line;
        }

        boolean headStartsWith(String ident) {
            return !head.isEmpty() && head.get(0).isIdent(ident);
        }

        String headText() {
            StringBuilder sb = new StringBuilder();
            Tok prev = null;
            for (Tok t : head) {
                if (prev != null && needsSpace(prev, t)) sb.append(' ');
                sb.append(t.type == TokType.STR ? "'" + t.text + "'" : t.text);
                prev = t;
            }
            return sb.toString();
        }

        private static boolean needsSpace(Tok a, Tok b) {
            if (b.type == TokType.OP && (b.text.equals(".") || b.text.equals(",") || b.text.equals(")")
                    || b.text.equals("(") || b.text.equals("[") || b.text.equals("]"))) return false;
            if (a.type == TokType.OP && (a.text.equals(".") || a.text.equals("(") || a.text.equals("["))) return false;
            return true;
        }
    }

    /** Parses tokens into a statement tree. Problems (unbalanced braces) are appended to {@code errors}. */
    static List<Node> parseTree(List<Tok> toks, List<String> errors) {
        int[] pos = {0};
        List<Node> nodes = parseBody(toks, pos, false, errors);
        return nodes;
    }

    private static boolean isContinuationOp(Tok t) {
        if (t.type != TokType.OP) return false;
        switch (t.text) {
            case "+": case "-": case "*": case "/": case "%": case "=": case "+=": case "-=": case "*=":
            case "/=": case ",": case ".": case "?.": case "?:": case "?": case ":": case "&&": case "||":
            case "==": case "!=": case "<": case ">": case "<=": case ">=": case "->": case "(": case "[":
            case "!":
                return true;
            default:
                return false;
        }
    }

    private static boolean startsContinuation(Tok t) {
        if (t.type == TokType.OP) {
            switch (t.text) {
                case ".": case "?.": case "?:": case "&&": case "||": case "==": case "!=": case "+=": case "-=":
                    return true;
                default:
                    return false;
            }
        }
        return false;
    }

    private static List<Node> parseBody(List<Tok> toks, int[] pos, boolean untilBrace, List<String> errors) {
        List<Node> out = new ArrayList<>();
        int n = toks.size();

        // Optional closure parameter list: "{ a, b ->"
        if (untilBrace) {
            int j = pos[0];
            int k = j;
            while (k < n && (toks.get(k).type == TokType.IDENT || toks.get(k).isOp(","))) k++;
            if (k > j && k < n && toks.get(k).isOp("->")) pos[0] = k + 1;
        }

        while (pos[0] < n) {
            Tok t = toks.get(pos[0]);
            if (t.isOp(";")) { pos[0]++; continue; }
            if (t.isOp("}")) {
                if (untilBrace) { return out; }
                errors.add("Unexpected '}' at line " + t.line);
                pos[0]++;
                continue;
            }

            int startLine = t.line;
            List<Tok> head = new ArrayList<>();
            int depth = 0; // () and []
            boolean blockFollows = false;
            while (pos[0] < n) {
                Tok c = toks.get(pos[0]);
                if (depth == 0 && !head.isEmpty()) {
                    if (c.isOp(";")) break;
                    if (c.isOp("}")) break;
                    if (c.nlBefore) {
                        Tok prev = head.get(head.size() - 1);
                        if (!isContinuationOp(prev) && !startsContinuation(c)) break;
                    }
                }
                if (c.isOp("(") || c.isOp("[")) depth++;
                else if (c.isOp(")") || c.isOp("]")) depth = Math.max(0, depth - 1);
                if (c.isOp("{")) {
                    if (depth == 0) { blockFollows = true; break; }
                    // closure/lambda inside call parentheses: swallow balanced braces into the head
                    int bd = 0;
                    while (pos[0] < n) {
                        Tok d = toks.get(pos[0]);
                        if (d.isOp("{")) bd++;
                        else if (d.isOp("}")) { bd--; if (bd == 0) { head.add(d); pos[0]++; break; } }
                        head.add(d);
                        pos[0]++;
                    }
                    continue;
                }
                head.add(c);
                pos[0]++;
            }

            Node node = new Node(head, head.isEmpty() ? startLine : head.get(0).line);
            if (head.isEmpty()) node = new Node(head, startLine);
            if (!head.isEmpty()) node.endLine = head.get(head.size() - 1).line;

            if (blockFollows) {
                Tok open = toks.get(pos[0]);
                pos[0]++; // consume '{'
                node.hasBlock = true;
                node.body = parseBody(toks, pos, true, errors);
                if (pos[0] < n && toks.get(pos[0]).isOp("}")) {
                    node.endLine = toks.get(pos[0]).line;
                    pos[0]++;
                } else {
                    errors.add("Missing '}' for block starting at line " + open.line);
                    node.endLine = toks.isEmpty() ? open.line : toks.get(n - 1).line;
                }
                // if / else if / else chains
                if (node.headStartsWith("if") || node.headStartsWith("else")) {
                    Node chainTail = node;
                    while (pos[0] < n && toks.get(pos[0]).isIdent("else")) {
                        Tok elseTok = toks.get(pos[0]);
                        pos[0]++;
                        List<Tok> eh = new ArrayList<>();
                        eh.add(elseTok);
                        if (pos[0] < n && toks.get(pos[0]).isIdent("if")) {
                            int d = 0;
                            while (pos[0] < n) {
                                Tok c = toks.get(pos[0]);
                                if (c.isOp("{") && d == 0) break;
                                if (c.isOp("(")) d++;
                                if (c.isOp(")")) d--;
                                eh.add(c);
                                pos[0]++;
                            }
                        }
                        Node elseNode = new Node(eh, elseTok.line);
                        if (pos[0] < n && toks.get(pos[0]).isOp("{")) {
                            pos[0]++;
                            elseNode.hasBlock = true;
                            elseNode.body = parseBody(toks, pos, true, errors);
                            if (pos[0] < n && toks.get(pos[0]).isOp("}")) {
                                elseNode.endLine = toks.get(pos[0]).line;
                                pos[0]++;
                            }
                        }
                        chainTail.elseNode = elseNode;
                        chainTail = elseNode;
                        node.endLine = elseNode.endLine;
                    }
                }
            }
            if (!head.isEmpty() || blockFollows) out.add(node);
        }
        return out;
    }

    // =====================================================================================
    // Statement analysis
    // =====================================================================================

    static final class Arg {
        final String name;     // null for positional
        final List<Tok> expr;

        Arg(String name, List<Tok> expr) {
            this.name = name;
            this.expr = expr;
        }
    }

    static final class Stmt {
        enum Kind { EMPTY, IMPORT, DECL, ASSIGN, CALL, CLASS, OTHER }

        Kind kind = Kind.OTHER;
        /** Dotted path: {@code android.defaultConfig.versionCode} or just {@code implementation}. */
        List<String> path = Collections.emptyList();
        String op;               // for ASSIGN: "=", "+=", "-="
        List<Tok> rhs;           // for ASSIGN/DECL
        List<Arg> args = Collections.emptyList(); // for CALL
        String declName;         // for DECL
        boolean hadParens;
        /** Tokens after the call's closing paren, if any (e.g. ".toString()"). */
        List<Tok> trailing = Collections.emptyList();

        String name() { return path.isEmpty() ? "" : path.get(path.size() - 1); }
        String pathText() { return join(path, "."); }
    }

    private static final java.util.Set<String> MODIFIERS = new java.util.HashSet<>(java.util.Arrays.asList(
            "def", "val", "var", "final", "static", "private", "public", "protected", "const", "lateinit", "abstract"));

    private static final java.util.Set<String> CLASS_KW = new java.util.HashSet<>(java.util.Arrays.asList(
            "class", "interface", "enum", "trait", "object"));

    static Stmt analyze(List<Tok> head) {
        Stmt s = new Stmt();
        if (head.isEmpty()) { s.kind = Stmt.Kind.EMPTY; return s; }
        Tok first = head.get(0);
        if (first.isIdent("import") || first.isIdent("package")) { s.kind = Stmt.Kind.IMPORT; return s; }
        if (first.isOp("@")) { // annotation line(s) before a declaration: drop them
            int k = 1;
            while (k < head.size() && (head.get(k).type == TokType.IDENT || head.get(k).isOp("."))) k++;
            if (k < head.size() && head.get(k).isOp("(")) {
                int d = 0;
                while (k < head.size()) {
                    if (head.get(k).isOp("(")) d++;
                    if (head.get(k).isOp(")")) { d--; if (d == 0) { k++; break; } }
                    k++;
                }
            }
            return analyze(head.subList(Math.min(k, head.size()), head.size()));
        }
        // class / interface / enum declarations (possibly preceded by modifiers)
        for (Tok t : head) {
            if (t.type == TokType.IDENT && CLASS_KW.contains(t.text)) { s.kind = Stmt.Kind.CLASS; return s; }
            if (t.type != TokType.IDENT || !MODIFIERS.contains(t.text)) {
                if (!(t.type == TokType.IDENT)) break;
                // allow generic words like "task" etc. only if they are not class keywords - stop scanning here
                break;
            }
        }

        int eq = -1;
        int depth = 0;
        for (int i = 0; i < head.size(); i++) {
            Tok t = head.get(i);
            if (t.isOp("(") || t.isOp("[") || t.isOp("<")) depth++;
            else if (t.isOp(")") || t.isOp("]") || t.isOp(">")) depth = Math.max(0, depth - 1);
            else if (depth == 0 && t.type == TokType.OP
                    && (t.text.equals("=") || t.text.equals("+=") || t.text.equals("-="))) { eq = i; break; }
            else if (depth == 0 && t.isIdent("by") && i >= 1 && head.get(i - 1).type == TokType.IDENT) {
                // Kotlin: val x by extra("v")
                s.kind = Stmt.Kind.DECL;
                s.declName = head.get(i - 1).text;
                List<Tok> rest = head.subList(i + 1, head.size());
                // extra("v") / extra { }
                if (!rest.isEmpty() && rest.get(0).isIdent("extra")) {
                    s.rhs = rest.size() > 1 ? new ArrayList<>(rest.subList(1, rest.size())) : new ArrayList<Tok>();
                } else {
                    s.rhs = new ArrayList<>(rest);
                }
                return s;
            }
        }

        if (eq > 0) {
            List<Tok> lhs = head.subList(0, eq);
            int k = 0;
            while (k < lhs.size() && lhs.get(k).type == TokType.IDENT && MODIFIERS.contains(lhs.get(k).text)) k++;
            List<Tok> core = lhs.subList(k, lhs.size());
            s.op = head.get(eq).text;
            s.rhs = new ArrayList<>(head.subList(eq + 1, head.size()));
            boolean declared = k > 0;
            if (core.size() >= 2 && core.get(core.size() - 1).type == TokType.IDENT
                    && (core.get(core.size() - 2).type == TokType.IDENT || core.get(core.size() - 2).isOp(">"))
                    && !core.get(core.size() - 2).isOp(".")) {
                declared = true;
                core = core.subList(core.size() - 1, core.size());
            }
            List<String> path = readPath(core);
            if (path != null) {
                s.path = path;
                if (declared && path.size() == 1) {
                    s.kind = Stmt.Kind.DECL;
                    s.declName = path.get(0);
                } else {
                    s.kind = Stmt.Kind.ASSIGN;
                }
                return s;
            }
            s.kind = Stmt.Kind.OTHER;
            return s;
        }

        // Leading modifiers without '=' (e.g. "def foo()" method declarations): not config.
        int k = 0;
        while (k < head.size() && head.get(k).type == TokType.IDENT && MODIFIERS.contains(head.get(k).text)) k++;
        if (k > 0) { s.kind = Stmt.Kind.OTHER; return s; }

        // Call: path [ '(' args ')' | commandArgs ]
        int i = 0;
        List<String> path = new ArrayList<>();
        if (head.get(0).type != TokType.IDENT) { s.kind = Stmt.Kind.OTHER; return s; }
        path.add(head.get(0).text);
        i = 1;
        while (i + 1 < head.size() && (head.get(i).isOp(".") || head.get(i).isOp("?."))
                && head.get(i + 1).type == TokType.IDENT) {
            path.add(head.get(i + 1).text);
            i += 2;
        }
        // Kotlin generic call: foo<Type>(...)
        if (i < head.size() && head.get(i).isOp("<")) {
            int d = 0;
            while (i < head.size()) {
                if (head.get(i).isOp("<")) d++;
                if (head.get(i).isOp(">")) { d--; if (d == 0) { i++; break; } }
                i++;
            }
        }
        s.path = path;
        s.kind = Stmt.Kind.CALL;
        if (i >= head.size()) return s;
        if (head.get(i).isOp("(")) {
            int close = matching(head, i);
            s.hadParens = true;
            s.args = splitArgs(head.subList(i + 1, Math.max(i + 1, close)));
            if (close + 1 < head.size()) s.trailing = new ArrayList<>(head.subList(close + 1, head.size()));
            return s;
        }
        // command expression: name arg1, arg2
        s.args = splitArgs(head.subList(i, head.size()));
        return s;
    }

    private static List<String> readPath(List<Tok> toks) {
        if (toks.isEmpty() || toks.get(0).type != TokType.IDENT) return null;
        List<String> p = new ArrayList<>();
        p.add(toks.get(0).text);
        int i = 1;
        while (i + 1 < toks.size() && (toks.get(i).isOp(".") || toks.get(i).isOp("?."))
                && toks.get(i + 1).type == TokType.IDENT) {
            p.add(toks.get(i + 1).text);
            i += 2;
        }
        // map style assignment target: a['b'] / a.b['c']
        if (i < toks.size() && toks.get(i).isOp("[")) {
            int close = matching(toks, i);
            if (close == toks.size() - 1 && close - i == 2 && toks.get(i + 1).type == TokType.STR) {
                p.add(toks.get(i + 1).text);
                return p;
            }
            return null;
        }
        return i == toks.size() ? p : null;
    }

    /** Index of the token closing the bracket opened at {@code open}, or last index if unbalanced. */
    static int matching(List<Tok> toks, int open) {
        int d = 0;
        for (int i = open; i < toks.size(); i++) {
            Tok t = toks.get(i);
            if (t.isOp("(") || t.isOp("[") || t.isOp("{")) d++;
            else if (t.isOp(")") || t.isOp("]") || t.isOp("}")) { d--; if (d == 0) return i; }
        }
        return toks.size() - 1;
    }

    static List<Arg> splitArgs(List<Tok> toks) {
        List<Arg> out = new ArrayList<>();
        int depth = 0;
        int start = 0;
        for (int i = 0; i <= toks.size(); i++) {
            boolean end = i == toks.size();
            if (!end) {
                Tok t = toks.get(i);
                if (t.isOp("(") || t.isOp("[") || t.isOp("{")) depth++;
                else if (t.isOp(")") || t.isOp("]") || t.isOp("}")) depth--;
            }
            if (end || (depth == 0 && toks.get(i).isOp(","))) {
                List<Tok> part = new ArrayList<>(toks.subList(start, i));
                if (!part.isEmpty()) {
                    String name = null;
                    if (part.size() >= 3 && (part.get(0).type == TokType.IDENT || part.get(0).type == TokType.STR)
                            && (part.get(1).isOp(":") || part.get(1).isOp("="))) {
                        name = part.get(0).text;
                        part = new ArrayList<>(part.subList(2, part.size()));
                    }
                    out.add(new Arg(name, part));
                }
                start = i + 1;
            }
        }
        return out;
    }

    // =====================================================================================
    // Evaluation
    // =====================================================================================

    /** {@code new Properties()} stand-in. */
    static final class PropsObj extends LinkedHashMap<String, Object> {}

    /** {@code project(':lib')} reference. */
    static final class ProjectRef {
        final String path;
        ProjectRef(String path) { this.path = path; }
        @Override public String toString() { return "project(" + path + ")"; }
    }

    /** {@code platform(...)} / {@code enforcedPlatform(...)} wrapper. */
    static final class PlatformRef {
        final Object inner;
        PlatformRef(Object inner) { this.inner = inner; }
    }

    /** A {@code files(...)} / {@code fileTree(...)} dependency value. */
    static final class FileDep {
        final List<String> paths;
        final boolean tree;
        FileDep(List<String> paths, boolean tree) { this.paths = paths; this.tree = tree; }
    }

    /** Dependency declared with map notation: {@code group:, name:, version:} or {@code name:, ext:}. */
    static final class MapDep {
        final Map<String, Object> map;
        MapDep(Map<String, Object> map) { this.map = map; }
    }

    /** A catalog accessor chain such as {@code libs.androidx.core}. */
    static final class CatalogRef {
        final String catalog;
        final List<String> segments;
        CatalogRef(String catalog, List<String> segments) { this.catalog = catalog; this.segments = segments; }
    }

    static final class Provider {
        final Object value;
        Provider(Object v) { this.value = v; }
    }

    static final class ProjectObj { final boolean root; ProjectObj(boolean root) { this.root = root; } }
    static final class ExtObj { }
    static final class StaticClass { final String name; StaticClass(String n) { name = n; } }

    /**
     * Evaluation environment shared by every script evaluated for one project.
     */
    static final class Env {
        /** gradle.properties plus -P style overrides. */
        final Map<String, String> props = new LinkedHashMap<>();
        /** Environment variables (injectable for deterministic tests / on-device use). */
        final Map<String, String> env = new LinkedHashMap<>();
        /** def/val/ext variables. */
        final Map<String, Object> vars = new LinkedHashMap<>();
        VersionCatalog catalog;
        File projectDir;
        File rootDir;
        /** Property keys read while evaluating (used to learn where versionCode/versionName come from). */
        final List<String> touchedProps = new ArrayList<>();
    }

    static final class Evaluator {
        private final Env env;
        private List<Tok> t;
        private int p;

        Evaluator(Env env) { this.env = env; }

        /** Evaluates a token range; never throws. */
        Object eval(List<Tok> toks) {
            if (toks == null || toks.isEmpty()) return UNKNOWN;
            Evaluator sub = new Evaluator(env);
            sub.t = toks;
            sub.p = 0;
            try {
                Object v = sub.ternary();
                if (sub.p < toks.size()) {
                    // trailing tokens we do not understand (e.g. a closure) - result still usable
                    Tok rest = toks.get(sub.p);
                    if (!rest.isOp("{")) return v;
                }
                return v;
            } catch (RuntimeException e) {
                return UNKNOWN;
            }
        }

        /** Evaluates a GString / string body. */
        Object interpolate(String raw, boolean interpolating) {
            StringBuilder sb = new StringBuilder();
            int n = raw.length();
            boolean unknown = false;
            for (int i = 0; i < n; i++) {
                char c = raw.charAt(i);
                if (c == '\\' && i + 1 < n) {
                    char d = raw.charAt(++i);
                    switch (d) {
                        case 'n': sb.append('\n'); break;
                        case 't': sb.append('\t'); break;
                        case 'r': sb.append('\r'); break;
                        case 'b': sb.append('\b'); break;
                        case 'f': sb.append('\f'); break;
                        case 'u':
                            if (i + 4 < n) {
                                try {
                                    sb.append((char) Integer.parseInt(raw.substring(i + 1, i + 5), 16));
                                    i += 4;
                                } catch (NumberFormatException e) { sb.append("\\u"); }
                            }
                            break;
                        case '\n': break; // line continuation
                        default: sb.append(d);
                    }
                    continue;
                }
                if (interpolating && c == '$' && i + 1 < n) {
                    char d = raw.charAt(i + 1);
                    if (d == '{') {
                        int depth = 0;
                        int j = i + 1;
                        for (; j < n; j++) {
                            char e = raw.charAt(j);
                            if (e == '{') depth++;
                            else if (e == '}') { depth--; if (depth == 0) break; }
                        }
                        if (j >= n) { sb.append(c); continue; }
                        String expr = raw.substring(i + 2, j);
                        Object v = eval(lex(expr, false));
                        if (v == UNKNOWN) unknown = true; else sb.append(str(v));
                        i = j;
                        continue;
                    }
                    if (Character.isJavaIdentifierStart(d)) {
                        int j = i + 1;
                        StringBuilder path = new StringBuilder();
                        while (j < n && Character.isJavaIdentifierPart(raw.charAt(j))) path.append(raw.charAt(j++));
                        while (j + 1 < n && raw.charAt(j) == '.' && Character.isJavaIdentifierStart(raw.charAt(j + 1))) {
                            path.append('.');
                            j++;
                            while (j < n && Character.isJavaIdentifierPart(raw.charAt(j))) path.append(raw.charAt(j++));
                        }
                        Object v = eval(lex(path.toString(), false));
                        if (v == UNKNOWN) unknown = true; else sb.append(str(v));
                        i = j - 1;
                        continue;
                    }
                }
                sb.append(c);
            }
            return unknown ? UNKNOWN : sb.toString();
        }

        // ---- grammar --------------------------------------------------------------------

        private Tok peek() { return p < t.size() ? t.get(p) : null; }
        private boolean acceptOp(String s) {
            Tok k = peek();
            if (k != null && k.isOp(s)) { p++; return true; }
            return false;
        }

        private Object ternary() {
            Object cond = elvis();
            Tok k = peek();
            if (k != null && k.isOp("?")) {
                p++;
                Object a = ternary();
                if (!acceptOp(":")) return UNKNOWN;
                Object b = ternary();
                if (cond == UNKNOWN) return UNKNOWN;
                return truthy(cond) ? a : b;
            }
            return cond;
        }

        private Object elvis() {
            Object left = or();
            while (true) {
                Tok k = peek();
                if (k != null && k.isOp("?:")) {
                    p++;
                    Object right = or();
                    if (left == UNKNOWN) continue; // stays unknown
                    left = truthy(left) ? left : right;
                } else if (k != null && k.isIdent("to")) { // Kotlin pair: "a" to "b"
                    p++;
                    Object right = or();
                    left = new PairObj(str(left), right);
                } else {
                    return left;
                }
            }
        }

        static final class PairObj {
            final String key; final Object value;
            PairObj(String k, Object v) { key = k; value = v; }
        }

        private Object or() {
            Object left = and();
            while (peek() != null && peek().isOp("||")) {
                p++;
                Object right = and();
                if (left != UNKNOWN && truthy(left)) { left = Boolean.TRUE; continue; }
                if (right != UNKNOWN && truthy(right) && left != UNKNOWN) { left = Boolean.TRUE; continue; }
                if (left == UNKNOWN || right == UNKNOWN) { left = right != UNKNOWN && truthy(right) ? Boolean.TRUE : UNKNOWN; continue; }
                left = Boolean.FALSE;
            }
            return left;
        }

        private Object and() {
            Object left = equality();
            while (peek() != null && peek().isOp("&&")) {
                p++;
                Object right = equality();
                if (left != UNKNOWN && !truthy(left)) { left = Boolean.FALSE; continue; }
                if (left == UNKNOWN || right == UNKNOWN) { left = (right != UNKNOWN && !truthy(right)) ? Boolean.FALSE : UNKNOWN; continue; }
                left = truthy(right);
            }
            return left;
        }

        private Object equality() {
            Object left = relational();
            while (peek() != null && (peek().isOp("==") || peek().isOp("!=") || peek().isOp("===") || peek().isOp("!=="))) {
                String op = t.get(p++).text;
                Object right = relational();
                if (left == UNKNOWN || right == UNKNOWN) { left = UNKNOWN; continue; }
                boolean eq = looseEquals(left, right);
                left = op.startsWith("!") ? !eq : eq;
            }
            return left;
        }

        private Object relational() {
            Object left = additive();
            while (peek() != null && (peek().isOp("<") || peek().isOp(">") || peek().isOp("<=") || peek().isOp(">="))) {
                String op = t.get(p++).text;
                Object right = additive();
                if (left == UNKNOWN || right == UNKNOWN) { left = UNKNOWN; continue; }
                Double a = num(left), b = num(right);
                if (a == null || b == null) { left = UNKNOWN; continue; }
                switch (op) {
                    case "<": left = a < b; break;
                    case ">": left = a > b; break;
                    case "<=": left = a <= b; break;
                    default: left = a >= b;
                }
            }
            return left;
        }

        private Object additive() {
            Object left = multiplicative();
            while (peek() != null && (peek().isOp("+") || peek().isOp("-"))) {
                String op = t.get(p++).text;
                Object right = multiplicative();
                left = arith(op, left, right);
            }
            return left;
        }

        private Object multiplicative() {
            Object left = unary();
            while (peek() != null && (peek().isOp("*") || peek().isOp("/") || peek().isOp("%"))) {
                String op = t.get(p++).text;
                Object right = unary();
                left = arith(op, left, right);
            }
            return left;
        }

        @SuppressWarnings("unchecked")
        private Object arith(String op, Object a, Object b) {
            if (a == UNKNOWN || b == UNKNOWN) return UNKNOWN;
            if (op.equals("+")) {
                if (a instanceof List) {
                    List<Object> r = new ArrayList<>((List<Object>) a);
                    if (b instanceof List) r.addAll((List<Object>) b); else r.add(b);
                    return r;
                }
                if (a instanceof String || b instanceof String) return str(a) + str(b);
            }
            Double x = num(a), y = num(b);
            if (x == null || y == null) return UNKNOWN;
            double r;
            switch (op) {
                case "+": r = x + y; break;
                case "-": r = x - y; break;
                case "*": r = x * y; break;
                case "/": if (y == 0) return UNKNOWN; r = x / y; break;
                default: if (y == 0) return UNKNOWN; r = x % y;
            }
            if (r == Math.rint(r) && Math.abs(r) < 9e15 && !(a instanceof Double) && !(b instanceof Double)) return (long) r;
            return r;
        }

        private Object unary() {
            Tok k = peek();
            if (k != null && k.isOp("!")) {
                p++;
                Object v = unary();
                return v == UNKNOWN ? UNKNOWN : (Object) !truthy(v);
            }
            if (k != null && k.isOp("-")) {
                p++;
                Object v = unary();
                Double d = num(v);
                if (d == null) return UNKNOWN;
                return (v instanceof Double) ? (Object) (-d) : (Object) (long) (-d);
            }
            if (k != null && k.isOp("+")) { p++; return unary(); }
            return cast();
        }

        private Object cast() {
            Object v = postfix();
            while (peek() != null && peek().isIdent("as")) {
                p++;
                Tok ty = peek();
                if (ty != null && ty.type == TokType.IDENT) p++;
                acceptOp("?");
                if (ty != null && v != UNKNOWN) {
                    switch (ty.text) {
                        case "Integer": case "Int": case "Long": {
                            Double d = num(v);
                            v = d != null ? (Object) (long) d.doubleValue() : v;
                            break;
                        }
                        case "String": v = v == null ? null : str(v); break;
                        case "Boolean": case "boolean": v = truthy(v); break;
                        default: break;
                    }
                }
            }
            return v;
        }

        private Object postfix() {
            Object v = primary();
            while (true) {
                Tok k = peek();
                if (k == null) return v;
                if (k.isOp(".") || k.isOp("?.") || k.isOp("*.")) {
                    boolean safe = k.isOp("?.");
                    p++;
                    Tok nameTok = peek();
                    if (nameTok == null) return UNKNOWN;
                    if (nameTok.type == TokType.STR) { // x."prop"
                        p++;
                        v = getProp(v, (String) interpolate(nameTok.text, nameTok.interpolating), safe);
                        continue;
                    }
                    if (nameTok.type != TokType.IDENT) return UNKNOWN;
                    p++;
                    String name = nameTok.text;
                    if (peek() != null && peek().isOp("(")) {
                        List<Object> args = parseCallArgs();
                        v = callMethod(v, name, args, safe);
                    } else {
                        v = getProp(v, name, safe);
                    }
                    skipClosure();
                    continue;
                }
                if (k.isOp("[")) {
                    p++;
                    Object idx = ternary();
                    if (!acceptOp("]")) return UNKNOWN;
                    v = index(v, idx);
                    continue;
                }
                return v;
            }
        }

        private void skipClosure() {
            if (peek() != null && peek().isOp("{")) {
                int d = 0;
                while (p < t.size()) {
                    Tok x = t.get(p++);
                    if (x.isOp("{")) d++;
                    else if (x.isOp("}")) { d--; if (d == 0) break; }
                }
            }
        }

        /** Parses "(" args ")" returning positional values; named args collected into a trailing map. */
        private List<Object> parseCallArgs() {
            List<Object> args = new ArrayList<>();
            Map<String, Object> named = null;
            if (!acceptOp("(")) return args;
            while (peek() != null && !peek().isOp(")")) {
                Tok k = peek();
                if (p + 1 < t.size() && (k.type == TokType.IDENT || k.type == TokType.STR)
                        && (t.get(p + 1).isOp(":") || (t.get(p + 1).isOp("=") && k.type == TokType.IDENT))) {
                    String name = k.type == TokType.STR ? k.text : k.text;
                    p += 2;
                    if (named == null) named = new LinkedHashMap<>();
                    named.put(name, ternary());
                } else if (k.isOp("{")) {
                    skipClosure();
                } else {
                    args.add(ternary());
                }
                if (!acceptOp(",")) break;
            }
            acceptOp(")");
            if (named != null) args.add(named);
            return args;
        }

        private Object primary() {
            Tok k = peek();
            if (k == null) return UNKNOWN;
            switch (k.type) {
                case NUM: {
                    p++;
                    String s = k.text.replace("_", "");
                    try {
                        if (s.startsWith("0x") || s.startsWith("0X")) return Long.parseLong(s.substring(2).replaceAll("[Ll]$", ""), 16);
                        if (s.matches("\\d+[LlGg]?")) return Long.parseLong(s.replaceAll("[LlGg]$", ""));
                        return Double.parseDouble(s.replaceAll("[FfDdGg]$", ""));
                    } catch (NumberFormatException e) { return UNKNOWN; }
                }
                case STR: {
                    p++;
                    return interpolate(k.text, k.interpolating);
                }
                case OP:
                    if (k.isOp("(")) {
                        p++;
                        Object v = ternary();
                        if (!acceptOp(")")) return UNKNOWN;
                        return v;
                    }
                    if (k.isOp("[")) { p++; return listOrMap(); }
                    if (k.isOp("{")) { skipClosure(); return UNKNOWN; }
                    p++;
                    return UNKNOWN;
                case IDENT:
                    break;
                default:
                    p++;
                    return UNKNOWN;
            }

            p++;
            String id = k.text;
            switch (id) {
                case "true": return Boolean.TRUE;
                case "false": return Boolean.FALSE;
                case "null": return null;
                case "new": {
                    Tok ty = peek();
                    if (ty == null || ty.type != TokType.IDENT) return UNKNOWN;
                    StringBuilder cls = new StringBuilder(ty.text);
                    p++;
                    while (peek() != null && peek().isOp(".") && p + 1 < t.size() && t.get(p + 1).type == TokType.IDENT) {
                        cls.append('.').append(t.get(p + 1).text);
                        p += 2;
                    }
                    List<Object> args = peek() != null && peek().isOp("(") ? parseCallArgs() : new ArrayList<>();
                    return construct(cls.toString(), args);
                }
                default:
                    break;
            }
            if (peek() != null && peek().isOp("(")) {
                List<Object> args = parseCallArgs();
                Object r = callFunction(id, args);
                skipClosure();
                return r;
            }
            return resolveName(id);
        }

        private Object listOrMap() {
            // after '['
            if (acceptOp("]")) return new ArrayList<Object>();
            if (peek() != null && peek().isOp(":") ) { p++; acceptOp("]"); return new LinkedHashMap<String, Object>(); }
            // map literal?  [a: 1, 'b': 2]
            boolean isMap = p + 1 < t.size()
                    && (t.get(p).type == TokType.IDENT || t.get(p).type == TokType.STR || t.get(p).type == TokType.NUM)
                    && t.get(p + 1).isOp(":");
            if (isMap) {
                Map<String, Object> m = new LinkedHashMap<>();
                while (peek() != null && !peek().isOp("]")) {
                    Tok key = t.get(p);
                    String name = key.type == TokType.STR ? str(interpolate(key.text, key.interpolating)) : key.text;
                    p++;
                    if (!acceptOp(":")) break;
                    m.put(name, ternary());
                    if (!acceptOp(",")) break;
                }
                acceptOp("]");
                return m;
            }
            List<Object> l = new ArrayList<>();
            while (peek() != null && !peek().isOp("]")) {
                l.add(ternary());
                if (!acceptOp(",")) break;
            }
            acceptOp("]");
            return l;
        }

        // ---- names, properties, functions --------------------------------------------------

        private Object resolveName(String id) {
            if (env.vars.containsKey(id)) return env.vars.get(id);
            switch (id) {
                case "project": case "this": return new ProjectObj(false);
                case "rootProject": return new ProjectObj(true);
                case "ext": case "extra": return new ExtObj();
                case "System": case "Integer": case "Long": case "Boolean": case "String": case "JavaVersion":
                case "Double": case "Math": case "JavaLanguageVersion": case "Locale": case "Character":
                    return new StaticClass(id);
                case "libs":
                    return new CatalogRef("libs", new ArrayList<String>());
                case "providers":
                    return new StaticClass("providers");
                default:
                    break;
            }
            if (env.catalog != null && env.catalog.hasCatalog(id)) return new CatalogRef(id, new ArrayList<String>());
            // Gradle resolves unknown bare names against project properties.
            if (env.props.containsKey(id)) { env.touchedProps.add(id); return env.props.get(id); }
            return UNKNOWN;
        }

        @SuppressWarnings("unchecked")
        private Object getProp(Object base, String name, boolean safe) {
            if (base == null) return safe ? null : UNKNOWN;
            if (base == UNKNOWN) return UNKNOWN;
            if (base instanceof ProjectObj) {
                ProjectObj po = (ProjectObj) base;
                switch (name) {
                    case "ext": case "extra": return new ExtObj();
                    case "properties": return new LinkedHashMap<String, Object>(env.props);
                    case "projectDir": return po.root ? env.rootDir : env.projectDir;
                    case "rootDir": return env.rootDir;
                    case "buildDir": return env.projectDir == null ? UNKNOWN : new File(env.projectDir, "build");
                    case "name": return env.projectDir == null ? UNKNOWN : env.projectDir.getName();
                    case "rootProject": return new ProjectObj(true);
                    default:
                        if (env.vars.containsKey(name)) return env.vars.get(name);
                        if (env.props.containsKey(name)) { env.touchedProps.add(name); return env.props.get(name); }
                        return UNKNOWN;
                }
            }
            if (base instanceof ExtObj) {
                return env.vars.containsKey(name) ? env.vars.get(name)
                        : (env.props.containsKey(name) ? env.props.get(name) : UNKNOWN);
            }
            if (base instanceof StaticClass) {
                String cls = ((StaticClass) base).name;
                if (cls.equals("JavaVersion") && name.startsWith("VERSION_")) return name;
                if (cls.equals("Integer") && name.equals("MAX_VALUE")) return (long) Integer.MAX_VALUE;
                return UNKNOWN;
            }
            if (base instanceof CatalogRef) {
                CatalogRef c = (CatalogRef) base;
                List<String> segs = new ArrayList<>(c.segments);
                segs.add(name);
                return new CatalogRef(c.catalog, segs);
            }
            if (base instanceof Map) {
                Map<String, Object> m = (Map<String, Object>) base;
                return m.containsKey(name) ? m.get(name) : (safe ? null : null);
            }
            if (base instanceof File) {
                File f = (File) base;
                switch (name) {
                    case "name": return f.getName();
                    case "path": case "absolutePath": return f.getAbsolutePath();
                    case "parentFile": return f.getParentFile();
                    case "text": return readSmallFile(f);
                    default: return UNKNOWN;
                }
            }
            if (base instanceof Provider) {
                Provider pv = (Provider) base;
                if (name.equals("orNull")) return pv.value;
                if (name.equals("isPresent") || name.equals("present")) return pv.value != null;
                return UNKNOWN;
            }
            if (base instanceof String) {
                if (name.equals("length")) return (long) ((String) base).length();
                return UNKNOWN;
            }
            if (base instanceof List) {
                if (name.equals("size") || name.equals("length")) return (long) ((List<Object>) base).size();
                return UNKNOWN;
            }
            return UNKNOWN;
        }

        @SuppressWarnings("unchecked")
        private Object index(Object base, Object idx) {
            if (base == UNKNOWN || idx == UNKNOWN) return UNKNOWN;
            if (base instanceof Map) return ((Map<String, Object>) base).get(str(idx));
            if (base instanceof ExtObj) return env.vars.containsKey(str(idx)) ? env.vars.get(str(idx)) : UNKNOWN;
            if (base instanceof List) {
                Double d = num(idx);
                List<Object> l = (List<Object>) base;
                if (d == null) return UNKNOWN;
                int i = d.intValue();
                if (i < 0) i += l.size();
                return i >= 0 && i < l.size() ? l.get(i) : null;
            }
            return UNKNOWN;
        }

        @SuppressWarnings("unchecked")
        private Object callMethod(Object base, String name, List<Object> args, boolean safe) {
            if (base == null) return safe ? null : UNKNOWN;
            if (base == UNKNOWN) return UNKNOWN;
            Object a0 = args.isEmpty() ? null : args.get(0);
            Object a1 = args.size() > 1 ? args.get(1) : null;
            if (a0 == UNKNOWN) return UNKNOWN;

            if (base instanceof ProjectObj || base instanceof ExtObj) {
                switch (name) {
                    case "findProperty": case "property": case "getProperty": {
                        String key = str(a0);
                        if (base instanceof ExtObj && env.vars.containsKey(key)) return env.vars.get(key);
                        if (env.vars.containsKey(key) && base instanceof ProjectObj) return env.vars.get(key);
                        env.touchedProps.add(key);
                        return env.props.get(key);
                    }
                    case "hasProperty": {
                        String key = str(a0);
                        env.touchedProps.add(key);
                        return env.props.containsKey(key) || env.vars.containsKey(key);
                    }
                    case "get": return env.vars.containsKey(str(a0)) ? env.vars.get(str(a0)) : env.props.get(str(a0));
                    case "has": return env.vars.containsKey(str(a0));
                    case "file": case "layout": return fileOf(a0, base instanceof ProjectObj && ((ProjectObj) base).root);
                    case "getRootProject": return new ProjectObj(true);
                    default: return UNKNOWN;
                }
            }
            if (base instanceof StaticClass) return callStatic(((StaticClass) base).name, name, args);
            if (base instanceof CatalogRef) {
                CatalogRef c = (CatalogRef) base;
                if (env.catalog == null) return UNKNOWN;
                Object r = env.catalog.resolve(c.catalog, c.segments);
                return r == null ? UNKNOWN : r;
            }
            if (base instanceof Provider) {
                Provider pv = (Provider) base;
                switch (name) {
                    case "getOrElse": return pv.value != null ? pv.value : a0;
                    case "orElse": return new Provider(pv.value != null ? pv.value : a0);
                    case "get": return pv.value != null ? pv.value : UNKNOWN;
                    case "getOrNull": return pv.value;
                    case "isPresent": return pv.value != null;
                    case "map": return UNKNOWN;
                    default: return UNKNOWN;
                }
            }
            if (base instanceof Map) {
                Map<String, Object> m = (Map<String, Object>) base;
                if (base instanceof PropsObj && name.equals("getProperty")) {
                    Object v = m.get(str(a0));
                    return v != null ? v : a1;
                }
                switch (name) {
                    case "get": case "getProperty": return m.get(str(a0));
                    case "getOrDefault": return m.containsKey(str(a0)) ? m.get(str(a0)) : a1;
                    case "containsKey": case "hasProperty": return m.containsKey(str(a0));
                    case "isEmpty": return m.isEmpty();
                    case "size": return (long) m.size();
                    case "load": case "put": case "setProperty": return UNKNOWN;
                    default: return UNKNOWN;
                }
            }
            if (base instanceof File) {
                File f = (File) base;
                switch (name) {
                    case "exists": return f.exists();
                    case "isFile": return f.isFile();
                    case "isDirectory": return f.isDirectory();
                    case "getName": return f.getName();
                    case "getPath": case "getAbsolutePath": return f.getAbsolutePath();
                    case "getText": return readSmallFile(f);
                    case "canRead": return f.canRead();
                    default: return UNKNOWN;
                }
            }
            if (base instanceof String) {
                String s = (String) base;
                switch (name) {
                    case "toString": case "toLowerCase": case "toUpperCase": case "trim": case "strip": case "intern":
                    case "toInteger": case "toInt": case "toLong": case "toBoolean": case "toDouble":
                    case "length": case "isEmpty": case "isBlank": case "isNotEmpty": case "isNullOrEmpty":
                    case "startsWith": case "endsWith": case "contains": case "replace": case "substring":
                    case "equals": case "equalsIgnoreCase": case "capitalize": case "toFile": case "concat":
                    case "padLeft": case "padRight":
                        return stringMethod(s, name, args);
                    default: return UNKNOWN;
                }
            }
            if (base instanceof Number || base instanceof Boolean) {
                switch (name) {
                    case "toString": return str(base);
                    case "toInteger": case "toInt": case "intValue": case "toLong": return base instanceof Number
                            ? (Object) ((Number) base).longValue() : UNKNOWN;
                    default: return UNKNOWN;
                }
            }
            if (base instanceof List) {
                List<Object> l = (List<Object>) base;
                switch (name) {
                    case "size": return (long) l.size();
                    case "isEmpty": return l.isEmpty();
                    case "contains": return l.contains(a0);
                    case "first": return l.isEmpty() ? null : l.get(0);
                    case "last": return l.isEmpty() ? null : l.get(l.size() - 1);
                    case "join": return joinObjects(l, a0 == null ? "," : str(a0));
                    default: return UNKNOWN;
                }
            }
            return UNKNOWN;
        }

        private Object stringMethod(String s, String name, List<Object> args) {
            Object a0 = args.isEmpty() ? null : args.get(0);
            Object a1 = args.size() > 1 ? args.get(1) : null;
            try {
                switch (name) {
                    case "toString": case "intern": return s;
                    case "toLowerCase": return s.toLowerCase(Locale.ROOT);
                    case "toUpperCase": return s.toUpperCase(Locale.ROOT);
                    case "trim": case "strip": return s.trim();
                    case "toInteger": case "toInt": case "toLong": {
                        String x = s.trim();
                        if (!x.matches("-?\\d+")) return UNKNOWN;
                        return Long.parseLong(x);
                    }
                    case "toDouble": return Double.parseDouble(s.trim());
                    case "toBoolean": {
                        String x = s.trim().toLowerCase(Locale.ROOT);
                        return x.equals("true") || x.equals("y") || x.equals("1");
                    }
                    case "length": return (long) s.length();
                    case "isEmpty": case "isNullOrEmpty": return s.isEmpty();
                    case "isNotEmpty": return !s.isEmpty();
                    case "isBlank": return s.trim().isEmpty();
                    case "startsWith": return s.startsWith(str(a0));
                    case "endsWith": return s.endsWith(str(a0));
                    case "contains": return s.contains(str(a0));
                    case "replace": return s.replace(str(a0), str(a1));
                    case "equals": return s.equals(str(a0));
                    case "equalsIgnoreCase": return s.equalsIgnoreCase(str(a0));
                    case "capitalize": return s.isEmpty() ? s : Character.toUpperCase(s.charAt(0)) + s.substring(1);
                    case "concat": return s + str(a0);
                    case "toFile": return new File(s);
                    case "substring": {
                        Double from = num(a0);
                        Double to = num(a1);
                        if (from == null) return UNKNOWN;
                        return to == null ? s.substring(from.intValue()) : s.substring(from.intValue(), to.intValue());
                    }
                    default: return UNKNOWN;
                }
            } catch (RuntimeException e) {
                return UNKNOWN;
            }
        }

        @SuppressWarnings("unchecked")
        private Object callStatic(String cls, String name, List<Object> args) {
            Object a0 = args.isEmpty() ? null : args.get(0);
            Object a1 = args.size() > 1 ? args.get(1) : null;
            switch (cls) {
                case "System":
                    switch (name) {
                        case "getenv":
                            if (args.isEmpty()) return new LinkedHashMap<String, Object>(env.env);
                            return env.env.get(str(a0));
                        case "getProperty": {
                            Object v = env.props.get("systemProp." + str(a0));
                            return v != null ? v : a1;
                        }
                        case "currentTimeMillis": return UNKNOWN;
                        default: return UNKNOWN;
                    }
                case "Integer": case "Long": case "Double": {
                    if (name.equals("parseInt") || name.equals("valueOf") || name.equals("parseLong")
                            || name.equals("toInteger") || name.equals("decode")) {
                        if (a0 instanceof Number) return ((Number) a0).longValue();
                        if (a0 instanceof String) {
                            try {
                                String s = ((String) a0).trim();
                                if (cls.equals("Double")) return Double.parseDouble(s);
                                return Long.parseLong(s);
                            } catch (NumberFormatException e) { return UNKNOWN; }
                        }
                    }
                    return UNKNOWN;
                }
                case "Boolean":
                    if (name.equals("parseBoolean") || name.equals("valueOf")) {
                        if (a0 instanceof Boolean) return a0;
                        return a0 != null && "true".equalsIgnoreCase(str(a0).trim());
                    }
                    return UNKNOWN;
                case "String":
                    if (name.equals("valueOf") || name.equals("format")) return a0 == null ? "null" : str(a0);
                    return UNKNOWN;
                case "JavaVersion":
                    if (name.equals("toVersion") || name.equals("valueOf")) {
                        String v = str(a0);
                        return v.startsWith("VERSION_") ? v : "VERSION_" + v.replace('.', '_');
                    }
                    return UNKNOWN;
                case "JavaLanguageVersion":
                    if (name.equals("of")) return str(a0);
                    return UNKNOWN;
                case "providers":
                    if (name.equals("gradleProperty") || name.equals("systemProperty")) {
                        env.touchedProps.add(str(a0));
                        return new Provider(env.props.get(str(a0)));
                    }
                    if (name.equals("environmentVariable")) return new Provider(env.env.get(str(a0)));
                    return UNKNOWN;
                case "Math":
                    if (name.equals("max") || name.equals("min")) {
                        Double x = num(a0), y = num(a1);
                        if (x == null || y == null) return UNKNOWN;
                        double r = name.equals("max") ? Math.max(x, y) : Math.min(x, y);
                        return (long) r;
                    }
                    return UNKNOWN;
                default:
                    return UNKNOWN;
            }
        }

        private Object callFunction(String name, List<Object> args) {
            Object a0 = args.isEmpty() ? null : args.get(0);
            if (a0 == UNKNOWN && !name.equals("listOf") && !name.equals("mapOf")) return UNKNOWN;
            switch (name) {
                case "file": return fileOf(a0, false);
                case "uri": case "getDefaultProguardFile": case "resolve": return a0;
                case "findProperty": case "property": {
                    env.touchedProps.add(str(a0));
                    return env.props.get(str(a0));
                }
                case "hasProperty": {
                    env.touchedProps.add(str(a0));
                    return env.props.containsKey(str(a0));
                }
                case "project": return new ProjectRef(str(a0));
                case "platform": case "enforcedPlatform": return new PlatformRef(a0);
                case "files": {
                    List<String> ps = new ArrayList<>();
                    for (Object o : args) addStringsTo(ps, o);
                    return new FileDep(ps, false);
                }
                case "fileTree": {
                    List<String> ps = new ArrayList<>();
                    Object dir = a0;
                    if (a0 instanceof Map) dir = ((Map<?, ?>) a0).get("dir");
                    if (dir != null && dir != UNKNOWN) ps.add(str(dir));
                    return new FileDep(ps, true);
                }
                case "listOf": case "arrayListOf": case "setOf": case "mutableListOf": case "arrayOf": {
                    List<Object> l = new ArrayList<>();
                    for (Object o : args) {
                        if (o instanceof List) l.addAll((List<Object>) o); else l.add(o);
                    }
                    return l;
                }
                case "mapOf": case "mutableMapOf": case "hashMapOf": {
                    Map<String, Object> m = new LinkedHashMap<>();
                    for (Object o : args) {
                        if (o instanceof PairObj) m.put(((PairObj) o).key, ((PairObj) o).value);
                        else if (o instanceof Map) m.putAll((Map<String, Object>) o);
                    }
                    return m;
                }
                case "release": return a0; // compileSdk { version = release(36) }
                case "extra": return new ExtObj();
                default: return UNKNOWN;
            }
        }

        @SuppressWarnings("unchecked")
        private void addStringsTo(List<String> out, Object o) {
            if (o instanceof List) { for (Object x : (List<Object>) o) addStringsTo(out, x); }
            else if (o instanceof File) out.add(((File) o).getPath());
            else if (o != null && o != UNKNOWN) out.add(str(o));
        }

        private Object construct(String cls, List<Object> args) {
            switch (cls) {
                case "Properties": case "java.util.Properties": return new PropsObj();
                case "File": case "java.io.File": {
                    if (args.isEmpty() || args.get(0) == UNKNOWN) return UNKNOWN;
                    if (args.size() == 1) return fileOf(args.get(0), false);
                    Object parent = args.get(0);
                    File base = parent instanceof File ? (File) parent : new File(str(parent));
                    return new File(base, str(args.get(1)));
                }
                case "ArrayList": case "LinkedList": case "HashSet": return new ArrayList<Object>();
                case "HashMap": case "LinkedHashMap": return new LinkedHashMap<String, Object>();
                default: return UNKNOWN;
            }
        }

        private Object fileOf(Object a0, boolean fromRoot) {
            if (a0 == null || a0 == UNKNOWN) return UNKNOWN;
            if (a0 instanceof File) return a0;
            File f = new File(str(a0));
            if (f.isAbsolute()) return f;
            File base = fromRoot ? env.rootDir : env.projectDir;
            if (base == null) base = env.projectDir != null ? env.projectDir : env.rootDir;
            return base == null ? f : new File(base, str(a0));
        }
    }

    // =====================================================================================
    // Value helpers
    // =====================================================================================

    static boolean truthy(Object v) {
        if (v == null) return false;
        if (v instanceof Boolean) return (Boolean) v;
        if (v instanceof Number) return ((Number) v).doubleValue() != 0;
        if (v instanceof String) return !((String) v).isEmpty();
        if (v instanceof List) return !((List<?>) v).isEmpty();
        if (v instanceof Map) return !((Map<?, ?>) v).isEmpty();
        return true;
    }

    static String str(Object v) {
        if (v == null) return "null";
        if (v instanceof Double) {
            double d = (Double) v;
            if (d == Math.rint(d) && Math.abs(d) < 1e15) return String.valueOf((long) d);
        }
        if (v instanceof File) return ((File) v).getPath();
        return String.valueOf(v);
    }

    static Double num(Object v) {
        if (v instanceof Number) return ((Number) v).doubleValue();
        if (v instanceof String) {
            try { return Double.parseDouble(((String) v).trim()); } catch (NumberFormatException e) { return null; }
        }
        return null;
    }

    private static boolean looseEquals(Object a, Object b) {
        if (a == null || b == null) return a == b;
        Double x = a instanceof Number ? num(a) : null;
        Double y = b instanceof Number ? num(b) : null;
        if (x != null && y != null) return x.doubleValue() == y.doubleValue();
        return str(a).equals(str(b));
    }

    static String join(List<?> items, String sep) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < items.size(); i++) {
            if (i > 0) sb.append(sep);
            sb.append(items.get(i));
        }
        return sb.toString();
    }

    private static String joinObjects(List<Object> items, String sep) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < items.size(); i++) {
            if (i > 0) sb.append(sep);
            sb.append(str(items.get(i)));
        }
        return sb.toString();
    }

    private static Object readSmallFile(File f) {
        if (f == null || !f.isFile() || f.length() > 64 * 1024) return UNKNOWN;
        try (BufferedReader r = new BufferedReader(new InputStreamReader(new FileInputStream(f), StandardCharsets.UTF_8))) {
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = r.readLine()) != null) sb.append(line).append('\n');
            return sb.toString();
        } catch (java.io.IOException e) {
            return UNKNOWN;
        }
    }
}
