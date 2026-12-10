// Mira Java tracer (v1). Compiles one Java source file with full debug info (javac -g), runs it in a second JVM
// under the Java Debug Interface (JDI) and records every executed line of the file's own classes together with the
// visible local variables, in the same trace.json format as the Python tracer.
//
// How: a breakpoint on every line location of the file's classes (library code runs at full speed), method-exit
// events for return values, exception events for exceptions that cross the file's frames. A small generated
// launcher captures System.out / System.err and runs either `call` (a Java expression evaluated in the scope of
// the file's first class) or the class's main method (`script`).
//
// Bundled into dist/mira.mjs as text; mira_record compiles it once into a temp folder (or runs it in source-file
// mode) as `java MiraJavaTracer params.json`. Requires a JDK 17+ (modules jdk.jdi and jdk.compiler).
// Do not edit by hand without running the e2e (node scripts/e2e.mjs).

import com.sun.jdi.AbsentInformationException;
import com.sun.jdi.ArrayReference;
import com.sun.jdi.ArrayType;
import com.sun.jdi.BooleanValue;
import com.sun.jdi.Bootstrap;
import com.sun.jdi.ByteValue;
import com.sun.jdi.CharValue;
import com.sun.jdi.ClassObjectReference;
import com.sun.jdi.ClassType;
import com.sun.jdi.DoubleValue;
import com.sun.jdi.Field;
import com.sun.jdi.FloatValue;
import com.sun.jdi.IntegerValue;
import com.sun.jdi.LocalVariable;
import com.sun.jdi.Location;
import com.sun.jdi.LongValue;
import com.sun.jdi.Method;
import com.sun.jdi.ObjectReference;
import com.sun.jdi.PrimitiveValue;
import com.sun.jdi.ReferenceType;
import com.sun.jdi.ShortValue;
import com.sun.jdi.StackFrame;
import com.sun.jdi.StringReference;
import com.sun.jdi.ThreadReference;
import com.sun.jdi.Value;
import com.sun.jdi.VirtualMachine;
import com.sun.jdi.VoidValue;
import com.sun.jdi.connect.Connector;
import com.sun.jdi.connect.ListeningConnector;
import com.sun.jdi.event.BreakpointEvent;
import com.sun.jdi.event.ClassPrepareEvent;
import com.sun.jdi.event.Event;
import com.sun.jdi.event.EventSet;
import com.sun.jdi.event.ExceptionEvent;
import com.sun.jdi.event.MethodExitEvent;
import com.sun.jdi.event.VMDeathEvent;
import com.sun.jdi.event.VMDisconnectEvent;
import com.sun.jdi.request.BreakpointRequest;
import com.sun.jdi.request.ClassPrepareRequest;
import com.sun.jdi.request.EventRequest;
import com.sun.jdi.request.EventRequestManager;
import com.sun.jdi.request.ExceptionRequest;
import com.sun.jdi.request.MethodExitRequest;
import com.sun.source.tree.ClassTree;
import com.sun.source.tree.CompilationUnitTree;
import com.sun.source.tree.ImportTree;
import com.sun.source.tree.MethodTree;
import com.sun.source.tree.Tree;
import com.sun.source.util.JavacTask;
import com.sun.source.util.SourcePositions;
import com.sun.source.util.Trees;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.SimpleJavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.ToolProvider;

public final class MiraJavaTracer {
  static final long T0 = System.currentTimeMillis();
  static final int MAX_REPR = 120, MAX_LIST = 200, MAX_DICT = 100, MAX_SET = 1000, MAX_DEPTH = 3, MAX_ATTRS = 30;
  static final int MAX_VAR_CHARS = 60000, CAP_TEXT = 20000, CAP_BYTES = 262144, MAX_TB_FRAMES = 40;
  static final long INT_LIMIT = 1L << 53;
  static final String LAUNCH = "MiraLaunch__", DRIVER = "MiraDriver__";

  /* ───────── parameters ───────── */
  static Map<String, Object> P;
  static String TARGET_FILE, TARGET_DIR, OUT_PATH, CALL, NAME, WORK;
  static boolean SCRIPT;
  static int MAX_STEPS;
  static long DEADLINE;
  static final List<String> CLASSPATH = new ArrayList<>();
  static final Set<String> USER_FOCUS = new HashSet<>();
  static String SOURCE_TEXT;
  static final List<String> SOURCE_LINES = new ArrayList<>();

  /* ───────── compile results ───────── */
  static String PKG = "";
  static final List<String> TOP_TYPES = new ArrayList<>();
  /** Import declarations of the target file, copied into the launcher so `call` sees the same names. */
  static final List<String> IMPORTS = new ArrayList<>();
  static final TreeSet<String> DECLARED = new TreeSet<>();
  static String MAIN_TYPE;

  /* ───────── recording state ───────── */
  static final class Ev {
    String kind;
    int line, depth, fid;
    String func;
    String body = "";
    long outBytes;
    String exType, exMessage;
    ObjectReference exObject; // exception whose message is filled in at the end (helpful NPE messages)
  }

  static final class Frame {
    final int fid, depth, abs;
    final String func;
    final Method method;
    Map<String, String> prev = new LinkedHashMap<>();

    Frame(int fid, String func, int depth, int abs, Method method) {
      this.fid = fid;
      this.func = func;
      this.depth = depth;
      this.abs = abs;
      this.method = method;
    }
  }

  static final List<Ev> EVENTS = new ArrayList<>();
  static final TreeMap<Integer, Integer> LINE_HITS = new TreeMap<>();
  static final ArrayList<Frame> STACK = new ArrayList<>();
  static final List<EventRequest> USER_REQ = new ArrayList<>();
  /**
   * One method-exit request per traced class, enabled only from a return instruction until that method has exited.
   * A method-exit request that stays enabled puts the thread in interpreter-only mode and makes library calls
   * (JSON parsing, crypto) ten times slower.
   */
  static final Map<ReferenceType, MethodExitRequest> EXIT_REQ = new HashMap<>();
  static final Map<ObjectReference, String> IMMUTABLE_CACHE = new HashMap<>();
  static final Map<Long, String[]> TRACEBACKS = new HashMap<>();
  static int LINE_COUNT = 0, NEXT_FID = 0;
  static boolean STOPPED = false, TRUNCATED = false, TIMED_OUT = false, FINISHED = false, BEGAN = false, ENDED = false;
  static String TRACER_ERROR;
  static String RESULT_JSON;
  static String JAVA_VERSION = System.getProperty("java.version", "?");
  static Map<String, Object> ERROR;
  static String STDOUT = "", STDERR = "";
  static int[] OUT_MAP = new int[] {0};
  static final StringBuilder JVM_ERR = new StringBuilder();

  static VirtualMachine VM;
  static EventRequestManager ERM;
  static ThreadReference MAIN;
  static ObjectReference OUT_REF, ERR_REF;
  static Field BAOS_COUNT, BAOS_BUF, DETAIL_MESSAGE;
  static ExceptionRequest EXC_REQ;
  static Process PROC;

  public static void main(String[] args) {
    try {
      run(args[0]);
      System.exit(0);
    } catch (Throwable t) {
      System.err.println("mira java tracer failed: " + t);
      t.printStackTrace();
      System.exit(3);
    }
  }

  /* ════════════════════════════════════════════ setup ════════════════════════════════════════════ */

  @SuppressWarnings("unchecked")
  static void run(String paramsPath) throws Exception {
    P = (Map<String, Object>) new JsonReader(Files.readString(Paths.get(paramsPath), StandardCharsets.UTF_8)).read();
    TARGET_FILE = (String) P.get("file");
    TARGET_DIR = new File(TARGET_FILE).getAbsoluteFile().getParent();
    OUT_PATH = (String) P.get("out");
    WORK = (String) P.get("work");
    CALL = (String) P.get("call");
    SCRIPT = Boolean.TRUE.equals(P.get("script"));
    NAME = (String) P.get("name");
    MAX_STEPS = P.get("max_steps") instanceof Number ? ((Number) P.get("max_steps")).intValue() : 2000;
    double timeout = P.get("timeout_sec") instanceof Number ? ((Number) P.get("timeout_sec")).doubleValue() : 30;
    long margin = (long) Math.min(1500, timeout * 150);
    DEADLINE = T0 + (long) (timeout * 1000) - margin;
    if (P.get("classpath") instanceof List) for (Object o : (List<Object>) P.get("classpath")) CLASSPATH.add(String.valueOf(o));
    if (P.get("focus") instanceof List) for (Object o : (List<Object>) P.get("focus")) USER_FOCUS.add(String.valueOf(o));

    byte[] raw = Files.readAllBytes(Paths.get(TARGET_FILE));
    SOURCE_TEXT = new String(raw, StandardCharsets.UTF_8);
    if (SOURCE_TEXT.startsWith("﻿")) SOURCE_TEXT = SOURCE_TEXT.substring(1);
    SOURCE_LINES.addAll(Arrays.asList(SOURCE_TEXT.split("\r\n|\r|\n", -1)));
    if (!SOURCE_LINES.isEmpty() && SOURCE_LINES.get(SOURCE_LINES.size() - 1).isEmpty()) SOURCE_LINES.remove(SOURCE_LINES.size() - 1);

    Path classes = Paths.get(WORK, "classes");
    Files.createDirectories(classes);
    if (!compileTarget(classes)) {
      writeTrace(true);
      return;
    }
    if (!compileLauncher(classes)) {
      writeTrace(true);
      return;
    }
    trace(classes);
  }

  static String userClasspath() {
    return String.join(File.pathSeparator, CLASSPATH);
  }

  /** Our classes folder first, then the user's entries; never an empty entry (which would mean the current folder). */
  static String classpathWith(Path classes) {
    return CLASSPATH.isEmpty() ? classes.toString() : classes + File.pathSeparator + userClasspath();
  }

  static String q(String simple) {
    return PKG.isEmpty() ? simple : PKG + "." + simple;
  }

  /** Compiles the target file (and any class it uses from the same folder) with full debug info. */
  static boolean compileTarget(Path classes) throws IOException {
    JavaCompiler jc = ToolProvider.getSystemJavaCompiler();
    if (jc == null) {
      setError("CompileError", "Không tìm thấy trình biên dịch Java (javac) trong JDK đang chạy. Cần cài JDK, không phải JRE.", "", null);
      return false;
    }
    DiagnosticCollector<JavaFileObject> dc = new DiagnosticCollector<>();
    StandardJavaFileManager fm = jc.getStandardFileManager(dc, Locale.ROOT, StandardCharsets.UTF_8);
    // 1. parse: package and top-level classes (the first one is the main class, as in the java source launcher)
    JavacTask parser = (JavacTask) jc.getTask(null, fm, new DiagnosticCollector<>(), List.of("-proc:none"), null,
        fm.getJavaFileObjects(new File(TARGET_FILE)));
    String text = Files.readString(Paths.get(TARGET_FILE), StandardCharsets.UTF_8);
    for (CompilationUnitTree cu : parser.parse()) {
      if (cu.getPackageName() != null) PKG = cu.getPackageName().toString();
      SourcePositions pos = Trees.instance(parser).getSourcePositions();
      for (ImportTree it : cu.getImports()) {
        long a = pos.getStartPosition(cu, it), b = pos.getEndPosition(cu, it);
        if (a >= 0 && b > a && b <= text.length()) IMPORTS.add(text.substring((int) a, (int) b).replaceAll("\\s+", " "));
      }
      for (Tree t : cu.getTypeDecls()) {
        if (t instanceof ClassTree ct) {
          String n = ct.getSimpleName().toString();
          if (!n.isEmpty()) TOP_TYPES.add(n);
          collectMethods(ct);
        }
      }
    }
    String stem = new File(TARGET_FILE).getName().replaceFirst("\\.java$", "");
    if (TOP_TYPES.isEmpty()) TOP_TYPES.add(stem); // implicitly declared class (compact source file)
    MAIN_TYPE = TOP_TYPES.get(0);
    // 2. compile: classes of the same folder (or package root) come from the source path, like multi-file programs
    String srcRoot = TARGET_DIR;
    if (!PKG.isEmpty()) {
      Path dir = Paths.get(TARGET_DIR);
      String[] parts = PKG.split("\\.");
      for (int i = parts.length - 1; i >= 0 && dir != null; i--) {
        if (dir.getFileName() == null || !dir.getFileName().toString().equals(parts[i])) {
          dir = null;
          break;
        }
        dir = dir.getParent();
      }
      srcRoot = dir == null ? null : dir.toString();
    }
    List<String> opts = new ArrayList<>(List.of("-g", "-encoding", "UTF-8", "-proc:none", "-implicit:class", "-Xlint:none", "-nowarn",
        "-d", classes.toString(), "-cp", classpathWith(classes)));
    if (srcRoot != null) {
      opts.add("-sourcepath");
      opts.add(srcRoot);
    }
    JavacTask task = (JavacTask) jc.getTask(null, fm, dc, opts, null, fm.getJavaFileObjects(new File(TARGET_FILE)));
    boolean ok;
    try {
      ok = task.call() && !hasErrors(dc);
    } catch (Throwable t) {
      ok = false;
    }
    if (!ok) {
      reportCompileErrors(dc, null);
      return false;
    }
    return true;
  }

  static void collectMethods(ClassTree ct) {
    for (Tree m : ct.getMembers()) {
      if (m instanceof MethodTree mt) {
        String n = mt.getName().toString();
        DECLARED.add(n.equals("<init>") ? ct.getSimpleName().toString() : n);
      } else if (m instanceof ClassTree inner) {
        collectMethods(inner);
      }
    }
  }

  static boolean hasErrors(DiagnosticCollector<JavaFileObject> dc) {
    for (javax.tools.Diagnostic<? extends JavaFileObject> d : dc.getDiagnostics()) {
      if (d.getKind() == javax.tools.Diagnostic.Kind.ERROR) return true;
    }
    return false;
  }

  static void reportCompileErrors(DiagnosticCollector<JavaFileObject> dc, String callNote) {
    StringBuilder tb = new StringBuilder();
    String first = null;
    Integer line = null;
    for (javax.tools.Diagnostic<? extends JavaFileObject> d : dc.getDiagnostics()) {
      if (d.getKind() != javax.tools.Diagnostic.Kind.ERROR) continue;
      String msg = d.getMessage(Locale.ROOT);
      String src = d.getSource() == null ? "" : new File(d.getSource().toUri().getPath()).getName();
      boolean inTarget = src.equals(new File(TARGET_FILE).getName());
      if (first == null) {
        StringBuilder m = new StringBuilder();
        for (String part : msg.split("\n")) {
          String t = part.trim();
          if (t.isEmpty() || t.startsWith("location:")) continue;
          if (m.length() > 0) m.append("; ");
          m.append(t.replaceAll("\\s+", " "));
        }
        first = m.toString();
      }
      if (line == null && inTarget && d.getLineNumber() > 0) line = (int) d.getLineNumber();
      if (callNote != null) tb.append(msg).append('\n');
      else tb.append(src).append(':').append(d.getLineNumber()).append(": error: ").append(msg).append('\n');
    }
    if (first == null) first = "javac không biên dịch được tệp";
    if (callNote != null) setError("CompileError", callNote + first, tb.toString(), null);
    else setError("CompileError", first, tb.toString(), line);
  }

  static void setError(String type, String message, String traceback, Integer line) {
    ERROR = new LinkedHashMap<>();
    ERROR.put("type", type);
    ERROR.put("message", message.length() > 2000 ? message.substring(0, 2000) : message);
    ERROR.put("traceback", traceback.length() > 6000 ? traceback.substring(traceback.length() - 6000) : traceback);
    if (line != null) ERROR.put("line", line);
  }

  static final class Src extends SimpleJavaFileObject {
    final String code;

    Src(String name, String code) {
      super(URI.create("string:///" + name + ".java"), JavaFileObject.Kind.SOURCE);
      this.code = code;
    }

    @Override
    public CharSequence getCharContent(boolean ignoreEncodingErrors) {
      return code;
    }
  }

  static String launcherSource(boolean extend, String body) {
    String pkg = PKG.isEmpty() ? "" : "package " + PKG + ";\n";
    return pkg
        + (IMPORTS.isEmpty() ? "" : String.join("\n", IMPORTS) + "\n")
        + "public final class " + LAUNCH + " {\n"
        + "  public static final java.io.ByteArrayOutputStream mira$out = new java.io.ByteArrayOutputStream();\n"
        + "  public static final java.io.ByteArrayOutputStream mira$err = new java.io.ByteArrayOutputStream();\n"
        + "  static void mira$begin() {\n  }\n"
        + "  static void mira$done(Object value) {\n  }\n"
        + "  static void mira$doneVoid() {\n  }\n"
        + "  static void mira$fail(Throwable error) {\n  }\n"
        + "  static void mira$end() {\n  }\n"
        + "  public static void main(String[] args) throws Exception {\n"
        + "    System.setOut(new java.io.PrintStream(mira$out, true, \"UTF-8\"));\n"
        + "    System.setErr(new java.io.PrintStream(mira$err, true, \"UTF-8\"));\n"
        + "    mira$begin();\n"
        + "    try {\n"
        + "      " + DRIVER + ".mira$run(args);\n"
        + "    } catch (Throwable error) {\n"
        + "      mira$fail(error);\n"
        + "    }\n"
        + "    System.out.flush();\n"
        + "    System.err.flush();\n"
        + "    mira$end();\n"
        + "  }\n"
        + "}\n"
        + "final class " + DRIVER + (extend ? " extends " + MAIN_TYPE : "") + " {\n"
        + "  static void mira$run(String[] args) throws Throwable {\n"
        + "    " + body + "\n"
        + "  }\n"
        + "}\n";
  }

  /** Compiles the launcher; `call` is tried in the scope of the first class, then as written, then qualified. */
  static boolean compileLauncher(Path classes) throws IOException {
    List<Object[]> forms = new ArrayList<>();
    String M = MAIN_TYPE;
    String done = LAUNCH + ".mira$done((Object) (%s));";
    String dv = "%s; " + LAUNCH + ".mira$doneVoid();";
    if (SCRIPT) {
      for (String c : new String[] {M + ".main(args)", M + ".main()", "new " + M + "().main(args)", "new " + M + "().main()"}) {
        forms.add(new Object[] {false, String.format(dv, c)});
      }
    } else {
      String call = CALL.trim();
      while (call.endsWith(";")) call = call.substring(0, call.length() - 1).trim();
      forms.add(new Object[] {true, String.format(done, call)});
      forms.add(new Object[] {true, String.format(dv, call)});
      forms.add(new Object[] {false, String.format(done, call)});
      forms.add(new Object[] {false, String.format(dv, call)});
      if (call.matches("(?s)[\\p{L}_$][\\p{L}\\p{N}_$]*\\s*\\(.*") && !call.startsWith(M + "(") && !call.startsWith("new ")) {
        forms.add(new Object[] {false, String.format(done, M + "." + call)});
        forms.add(new Object[] {false, String.format(dv, M + "." + call)});
      }
    }
    JavaCompiler jc = ToolProvider.getSystemJavaCompiler();
    DiagnosticCollector<JavaFileObject> report = null;
    for (int k = 0; k < forms.size(); k++) {
      Object[] f = forms.get(k);
      DiagnosticCollector<JavaFileObject> dc = new DiagnosticCollector<>();
      StandardJavaFileManager fm = jc.getStandardFileManager(dc, Locale.ROOT, StandardCharsets.UTF_8);
      List<String> opts = new ArrayList<>(List.of("-g", "-encoding", "UTF-8", "-proc:none", "-implicit:none", "-Xlint:none", "-nowarn",
          "-d", classes.toString(), "-cp", classpathWith(classes)));
      JavacTask task = (JavacTask) jc.getTask(null, fm, dc, opts, null, List.of(new Src(LAUNCH, launcherSource((Boolean) f[0], (String) f[1]))));
      boolean ok;
      try {
        ok = task.call() && !hasErrors(dc);
      } catch (Throwable t) {
        ok = false;
      }
      if (ok) return true;
      // Keep the diagnostics of the plain form (the call as written, no subclass) for the error message.
      if (report == null || (!SCRIPT && k == 2)) report = dc;
    }
    String what = SCRIPT ? "Không chạy được hàm main của " + M + ": " : "Biểu thức call `" + CALL + "` không biên dịch được: ";
    reportCompileErrors(report, what);
    return false;
  }

  /* ════════════════════════════════════════════ running ════════════════════════════════════════════ */

  static void trace(Path classes) throws Exception {
    ListeningConnector lc = null;
    for (ListeningConnector c : Bootstrap.virtualMachineManager().listeningConnectors()) {
      if (c.name().equals("com.sun.jdi.SocketListen")) lc = c;
    }
    if (lc == null) throw new IllegalStateException("JDI SocketListen connector not found");
    Map<String, Connector.Argument> ca = lc.defaultArguments();
    ca.get("port").setValue("0");
    if (ca.containsKey("localAddress")) ca.get("localAddress").setValue("127.0.0.1");
    if (ca.containsKey("timeout")) ca.get("timeout").setValue(String.valueOf(Math.max(2000, DEADLINE - System.currentTimeMillis())));
    String address = lc.startListening(ca);
    String port = address.substring(address.lastIndexOf(':') + 1);

    String javaExe = Paths.get(System.getProperty("java.home"), "bin", File.separatorChar == '\\' ? "java.exe" : "java").toString();
    List<String> cmd = new ArrayList<>(List.of(javaExe,
        "-agentlib:jdwp=transport=dt_socket,server=n,suspend=y,address=127.0.0.1:" + port,
        "-XX:+UseSerialGC", "-XX:TieredStopAtLevel=1", "-XX:-UsePerfData", "-Xshare:auto",
        "-Dfile.encoding=UTF-8", "-Dstdout.encoding=UTF-8", "-Dstderr.encoding=UTF-8", "-Djava.awt.headless=true",
        "-cp", classpathWith(classes), q(LAUNCH)));
    ProcessBuilder pb = new ProcessBuilder(cmd).directory(new File(TARGET_DIR));
    PROC = pb.start();
    drain(PROC.getInputStream());
    drain(PROC.getErrorStream());
    Object stdin = P.get("stdin");
    try (OutputStream os = PROC.getOutputStream()) {
      if (stdin instanceof String s) os.write(s.getBytes(StandardCharsets.UTF_8));
    } catch (IOException ignored) {
      // the program may exit before reading
    }
    try {
      VM = lc.accept(ca);
    } finally {
      try {
        lc.stopListening(ca);
      } catch (Exception ignored) {
        // already closed
      }
    }
    ERM = VM.eventRequestManager();
    try {
      loop();
    } finally {
      if (!FINISHED) {
        finish(null, false);
      }
      try {
        if (!PROC.waitFor(1500, java.util.concurrent.TimeUnit.MILLISECONDS)) killProcess();
      } catch (InterruptedException ignored) {
        killProcess();
      }
    }
  }

  static void killProcess() {
    if (PROC == null) return;
    PROC.descendants().forEach(ProcessHandle::destroyForcibly);
    PROC.destroyForcibly();
  }

  static void drain(InputStream in) {
    Thread t = new Thread(() -> {
      byte[] buf = new byte[4096];
      try {
        int n;
        while ((n = in.read(buf)) > 0) {
          synchronized (JVM_ERR) {
            if (JVM_ERR.length() < 8000) JVM_ERR.append(new String(buf, 0, n, StandardCharsets.UTF_8));
          }
        }
      } catch (IOException ignored) {
        // process ended
      }
    });
    t.setDaemon(true);
    t.start();
  }

  static void loop() throws Exception {
    com.sun.jdi.event.EventQueue queue = VM.eventQueue();
    boolean dead = false;
    while (!dead) {
      long left = DEADLINE - System.currentTimeMillis();
      if (left <= 0) {
        onTimeout();
        return;
      }
      EventSet set;
      try {
        set = queue.remove(Math.min(left, 250));
      } catch (com.sun.jdi.VMDisconnectedException e) {
        return;
      }
      if (set == null) continue;
      for (Event ev : set) {
        try {
          if (ev instanceof VMDeathEvent || ev instanceof VMDisconnectEvent) {
            dead = true;
          } else if (ev instanceof com.sun.jdi.event.VMStartEvent) {
            onStart();
          } else if (ev instanceof ClassPrepareEvent cp) {
            onPrepare(cp.referenceType());
          } else if (ev instanceof BreakpointEvent bp) {
            Object hook = bp.request().getProperty("hook");
            if (hook != null) onHook((String) hook, bp.thread());
            else if (!STOPPED && (MAIN == null || bp.thread().equals(MAIN))) {
              if (bp.request().getProperty("noline") == null) onLine(bp.thread(), bp.location());
              if (!STOPPED && bp.request().getProperty("ret") != null) armExit(bp.location());
            }
          } else if (ev instanceof MethodExitEvent mx) {
            if (EXIT_REQ.containsValue((MethodExitRequest) mx.request())) {
              try {
                mx.request().disable();
              } catch (Exception ignored) {
                // deleted when recording stopped
              }
            }
            if (!STOPPED && (MAIN == null || mx.thread().equals(MAIN))) onExit(mx);
          } else if (ev instanceof ExceptionEvent xe) {
            if (!STOPPED) onException(xe);
          }
        } catch (com.sun.jdi.VMDisconnectedException e) {
          dead = true;
        } catch (Exception e) {
          if (TRACER_ERROR == null) TRACER_ERROR = e.getClass().getSimpleName() + ": " + e.getMessage();
          stopRecording();
        }
      }
      if (FINISHED) {
        try {
          VM.exit(0);
        } catch (Exception ignored) {
          // gone already
        }
        return;
      }
      if (!dead) {
        try {
          set.resume();
        } catch (com.sun.jdi.VMDisconnectedException e) {
          dead = true;
        }
      }
    }
  }

  static void onStart() {
    ClassPrepareRequest l = ERM.createClassPrepareRequest();
    l.addClassFilter(q(LAUNCH));
    l.setSuspendPolicy(EventRequest.SUSPEND_EVENT_THREAD);
    l.enable();
    USER_REQ.add(l);
    for (String t : TOP_TYPES) {
      for (String pattern : new String[] {q(t), q(t) + "$*"}) {
        ClassPrepareRequest r = ERM.createClassPrepareRequest();
        r.addClassFilter(pattern);
        r.setSuspendPolicy(EventRequest.SUSPEND_EVENT_THREAD);
        r.enable();
        USER_REQ.add(r);
      }
    }
    for (ReferenceType rt : VM.classesByName("java.lang.Runtime")) {
      for (Method m : rt.methodsByName("exit")) {
        if (m.location() == null) continue;
        BreakpointRequest br = ERM.createBreakpointRequest(m.location());
        br.putProperty("hook", "exit");
        br.setSuspendPolicy(EventRequest.SUSPEND_EVENT_THREAD);
        br.enable();
      }
    }
    for (ReferenceType rt : VM.classesByName("java.lang.Throwable")) DETAIL_MESSAGE = rt.fieldByName("detailMessage");
  }

  static boolean isUserClass(String name) {
    for (String t : TOP_TYPES) {
      String n = q(t);
      if (name.equals(n) || name.startsWith(n + "$")) return true;
    }
    return false;
  }

  static String displayName(Method m) {
    String raw = m.name();
    if (raw.equals("<init>")) return simpleName(m.declaringType().name());
    return raw;
  }

  /**
   * Methods of the file's classes that are traced: the ones written in the file (default constructors, enum values()
   * and record accessors generated by javac are skipped), their lambdas, and static initializers only in script mode.
   */
  static boolean inFocus(Method m) {
    String raw = m.name();
    if (m.isBridge() || m.isAbstract() || m.isNative()) return false;
    boolean lambda = raw.startsWith("lambda$");
    if (m.isSynthetic() && !lambda) return false;
    if (raw.equals("<clinit>")) return USER_FOCUS.isEmpty() ? SCRIPT : USER_FOCUS.contains("<clinit>");
    if (lambda) {
      int end = raw.lastIndexOf('$');
      String enc = end > 7 ? raw.substring(7, end) : "";
      if (!USER_FOCUS.isEmpty()) return USER_FOCUS.contains(enc);
      return DECLARED.contains(enc) || enc.equals("static") || enc.equals("new");
    }
    String disp = displayName(m);
    if (!DECLARED.contains(disp)) return false;
    return USER_FOCUS.isEmpty() || USER_FOCUS.contains(raw) || USER_FOCUS.contains(disp);
  }

  static void onPrepare(ReferenceType rt) {
    String name = rt.name();
    if (name.equals(q(LAUNCH))) {
      for (Method m : rt.methods()) {
        String n = m.name();
        if (!n.startsWith("mira$") || m.location() == null) continue;
        BreakpointRequest br = ERM.createBreakpointRequest(m.location());
        br.putProperty("hook", n.substring(5));
        br.setSuspendPolicy(EventRequest.SUSPEND_EVENT_THREAD);
        br.enable();
      }
      return;
    }
    if (STOPPED || !isUserClass(name)) return;
    boolean exitAlways = !VM.canGetBytecodes();
    boolean any = false;
    for (Method m : rt.methods()) {
      if (!inFocus(m)) continue;
      List<Location> locs;
      try {
        locs = m.allLineLocations();
      } catch (AbsentInformationException e) {
        continue;
      }
      // code index -> {starts a line, is a return instruction}
      Map<Long, boolean[]> marks = new TreeMap<>();
      for (Location loc : locs) marks.computeIfAbsent(loc.codeIndex(), k -> new boolean[2])[0] = true;
      if (!exitAlways) for (long idx : returnIndexes(m)) marks.computeIfAbsent(idx, k -> new boolean[2])[1] = true;
      for (Map.Entry<Long, boolean[]> en : marks.entrySet()) {
        Location loc = m.locationOfCodeIndex(en.getKey());
        if (loc == null) continue;
        BreakpointRequest br = ERM.createBreakpointRequest(loc);
        if (!en.getValue()[0]) br.putProperty("noline", Boolean.TRUE);
        if (en.getValue()[1]) br.putProperty("ret", Boolean.TRUE);
        br.setSuspendPolicy(EventRequest.SUSPEND_EVENT_THREAD);
        if (MAIN != null) br.addThreadFilter(MAIN);
        br.enable();
        USER_REQ.add(br);
        any = true;
      }
    }
    if (any) {
      MethodExitRequest mx = ERM.createMethodExitRequest();
      mx.addClassFilter(rt);
      if (MAIN != null) mx.addThreadFilter(MAIN);
      mx.setSuspendPolicy(EventRequest.SUSPEND_EVENT_THREAD);
      if (exitAlways) mx.enable();
      else EXIT_REQ.put(rt, mx);
      USER_REQ.add(mx);
    }
  }

  /** Arms the method-exit request of the class whose return instruction is about to run. */
  static void armExit(Location loc) {
    MethodExitRequest mx = EXIT_REQ.get(loc.declaringType());
    if (mx != null && !mx.isEnabled()) mx.enable();
  }

  /** Code indexes of the return instructions of a method (walks the bytecode instruction by instruction). */
  static List<Long> returnIndexes(Method m) {
    List<Long> out = new ArrayList<>();
    byte[] c;
    try {
      c = m.bytecodes();
    } catch (Exception e) {
      return out;
    }
    int pc = 0;
    while (pc < c.length) {
      int op = c[pc] & 0xff;
      if (op >= 0xac && op <= 0xb1) out.add((long) pc); // ireturn .. return
      int len = opLength(c, pc);
      if (len <= 0) break;
      pc += len;
    }
    return out;
  }

  static int opLength(byte[] c, int pc) {
    int op = c[pc] & 0xff;
    switch (op) {
      case 0x10, 0x12, 0x15, 0x16, 0x17, 0x18, 0x19, 0x36, 0x37, 0x38, 0x39, 0x3a, 0xa9, 0xbc:
        return 2;
      case 0x11, 0x13, 0x14, 0x84, 0xb2, 0xb3, 0xb4, 0xb5, 0xb6, 0xb7, 0xb8, 0xbb, 0xbd, 0xc0, 0xc1, 0xc6, 0xc7:
        return 3;
      case 0xc5:
        return 4;
      case 0xb9, 0xba, 0xc8, 0xc9:
        return 5;
      case 0xc4: // wide
        return pc + 1 < c.length && (c[pc + 1] & 0xff) == 0x84 ? 6 : 4;
      case 0xaa: { // tableswitch
        int p = (pc + 4) & ~3;
        if (p + 12 > c.length) return -1;
        int lo = i32(c, p + 4), hi = i32(c, p + 8);
        return p + 12 + (hi - lo + 1) * 4 - pc;
      }
      case 0xab: { // lookupswitch
        int p = (pc + 4) & ~3;
        if (p + 8 > c.length) return -1;
        return p + 8 + i32(c, p + 4) * 8 - pc;
      }
      default:
        return op >= 0x99 && op <= 0xa8 ? 3 : 1; // if*, goto, jsr
    }
  }

  static int i32(byte[] c, int p) {
    return ((c[p] & 0xff) << 24) | ((c[p + 1] & 0xff) << 16) | ((c[p + 2] & 0xff) << 8) | (c[p + 3] & 0xff);
  }

  static void onHook(String hook, ThreadReference th) throws Exception {
    switch (hook) {
      case "begin" -> {
        BEGAN = true;
        MAIN = th;
        ReferenceType lt = VM.classesByName(q(LAUNCH)).get(0);
        OUT_REF = (ObjectReference) lt.getValue(lt.fieldByName("mira$out"));
        ERR_REF = (ObjectReference) lt.getValue(lt.fieldByName("mira$err"));
        BAOS_COUNT = OUT_REF.referenceType().fieldByName("count");
        BAOS_BUF = OUT_REF.referenceType().fieldByName("buf");
        EXC_REQ = ERM.createExceptionRequest(null, true, true);
        EXC_REQ.addThreadFilter(th);
        EXC_REQ.setSuspendPolicy(EventRequest.SUSPEND_EVENT_THREAD);
        EXC_REQ.enable();
        USER_REQ.add(EXC_REQ);
      }
      case "done" -> {
        List<Value> a = th.frame(0).getArgumentValues();
        RESULT_JSON = serTop(a.isEmpty() ? null : a.get(0));
      }
      case "doneVoid" -> RESULT_JSON = null;
      case "fail" -> {
        List<Value> a = th.frame(0).getArgumentValues();
        stopRecording();
        onFail(th, a.isEmpty() ? null : (ObjectReference) a.get(0));
      }
      case "end" -> {
        ENDED = true;
        finish(th, true);
      }
      case "exit" -> {
        if (!BEGAN || ENDED) return;
        List<Value> a = th.frame(0).getArgumentValues();
        int status = a.isEmpty() || !(a.get(0) instanceof IntegerValue iv) ? 0 : iv.value();
        if (status != 0 && ERROR == null) setError("SystemExit", "System.exit(" + status + ")", "", null);
        ENDED = true;
        finish(th, true);
      }
      default -> {
        // unknown hook
      }
    }
  }

  /* ───────── line, return and exception events ───────── */

  static void onLine(ThreadReference th, Location loc) throws Exception {
    Method m = loc.method();
    if (LINE_COUNT >= MAX_STEPS) {
      TRUNCATED = true;
      stopRecording();
      writeSnapshot();
      return;
    }
    int abs = th.frameCount();
    while (!STACK.isEmpty() && STACK.get(STACK.size() - 1).abs > abs) STACK.remove(STACK.size() - 1);
    Frame f = STACK.isEmpty() ? null : STACK.get(STACK.size() - 1);
    if (f != null && f.abs == abs && !f.method.equals(m)) {
      STACK.remove(STACK.size() - 1);
      f = null;
    }
    StackFrame sf = th.frame(0);
    long out = outBytes();
    if (f == null || f.abs != abs) {
      f = new Frame(++NEXT_FID, displayName(m), STACK.size() + 1, abs, m);
      STACK.add(f);
      Captured c = capture(sf, f);
      Ev call = ev("call", m.location() != null && m.location().lineNumber() > 0 ? m.location().lineNumber() : loc.lineNumber(), f, out);
      call.body = ",\"args\":" + c.localsJson + ",\"types\":" + c.typesJson;
      emitLine(f, loc.lineNumber(), c, out);
    } else {
      emitLine(f, loc.lineNumber(), capture(sf, f), out);
    }
  }

  static void emitLine(Frame f, int line, Captured c, long out) {
    LINE_COUNT++;
    Ev e = ev("line", line, f, out);
    e.body = ",\"locals\":" + c.localsJson + ",\"types\":" + c.typesJson + ",\"changed\":" + c.changedJson;
    LINE_HITS.merge(line, 1, Integer::sum);
  }

  static Ev ev(String kind, int line, Frame f, long out) {
    Ev e = new Ev();
    e.kind = kind;
    e.line = line;
    e.func = f.func;
    e.depth = f.depth;
    e.fid = f.fid;
    e.outBytes = out;
    EVENTS.add(e);
    return e;
  }

  static final class Captured {
    String localsJson, typesJson, changedJson;
  }

  static Captured capture(StackFrame sf, Frame f) throws Exception {
    LinkedHashMap<String, String> cur = new LinkedHashMap<>();
    LinkedHashMap<String, String> types = new LinkedHashMap<>();
    if (!f.method.isStatic()) {
      ObjectReference self = sf.thisObject();
      if (self != null) {
        cur.put("this", serTop(self));
        types.put("this", typeOf(self, null));
      }
    }
    List<LocalVariable> vars;
    try {
      vars = sf.visibleVariables();
    } catch (AbsentInformationException e) {
      vars = List.of();
    }
    Map<LocalVariable, Value> vals = vars.isEmpty() ? Map.of() : sf.getValues(vars);
    for (LocalVariable lv : vars) {
      Value v = vals.get(lv);
      cur.put(lv.name(), serTop(v));
      types.put(lv.name(), typeOf(v, lv.typeName()));
    }
    List<String> changed = new ArrayList<>();
    for (Map.Entry<String, String> e : cur.entrySet()) {
      if (!e.getValue().equals(f.prev.get(e.getKey()))) changed.add(e.getKey());
    }
    f.prev = cur;
    Captured c = new Captured();
    StringBuilder sb = new StringBuilder("{");
    for (Map.Entry<String, String> e : cur.entrySet()) {
      if (sb.length() > 1) sb.append(',');
      sb.append(J.str(e.getKey())).append(':').append(e.getValue());
    }
    c.localsJson = sb.append('}').toString();
    sb = new StringBuilder("{");
    for (Map.Entry<String, String> e : types.entrySet()) {
      if (sb.length() > 1) sb.append(',');
      sb.append(J.str(e.getKey())).append(':').append(J.str(e.getValue()));
    }
    c.typesJson = sb.append('}').toString();
    sb = new StringBuilder("[");
    for (String n : changed) {
      if (sb.length() > 1) sb.append(',');
      sb.append(J.str(n));
    }
    c.changedJson = sb.append(']').toString();
    return c;
  }

  static void onExit(MethodExitEvent e) throws Exception {
    if (STACK.isEmpty()) return;
    Frame f = STACK.get(STACK.size() - 1);
    if (!f.method.equals(e.method())) return;
    Value rv = e.returnValue();
    String val, type;
    if (rv == null && e.method().returnTypeName().equals("void") || rv instanceof VoidValue) {
      val = "null";
      type = "void";
    } else {
      val = serTop(rv);
      type = typeOf(rv, e.method().returnTypeName());
    }
    int line = e.location() != null ? e.location().lineNumber() : -1;
    Ev r = ev("return", line > 0 ? line : lastLine(f), f, outBytes());
    r.body = ",\"value\":" + val + ",\"type\":" + J.str(type);
    STACK.remove(STACK.size() - 1);
  }

  static int lastLine(Frame f) {
    for (int k = EVENTS.size() - 1; k >= 0; k--) {
      Ev e = EVENTS.get(k);
      if (e.fid == f.fid && e.kind.equals("line")) return e.line;
    }
    return 0;
  }

  static void onException(ExceptionEvent e) throws Exception {
    ThreadReference th = e.thread();
    ObjectReference ex = e.exception();
    Location catchLoc = e.catchLocation();
    boolean toLauncher = catchLoc == null || catchLoc.declaringType().name().equals(q(LAUNCH));
    if (STACK.isEmpty() && !toLauncher) return;
    // Libraries throw and catch many exceptions internally (class loading, parsing): skip those without asking
    // for the stack, unless the throw or the catch is in the learner's code.
    if (!toLauncher && !isUserClass(e.location().declaringType().name()) && !isUserClass(catchLoc.declaringType().name())) return;
    List<StackFrame> frames = th.frames();
    int n = frames.size();
    if (toLauncher) rememberTraceback(ex, frames);
    if (STACK.isEmpty()) return;
    int catchAbs = 0;
    if (catchLoc != null) {
      Method cm = catchLoc.method();
      for (int i = 0; i < n; i++) {
        if (frames.get(i).location().method().equals(cm)) {
          catchAbs = n - i;
          break;
        }
      }
    }
    if (catchAbs > STACK.get(STACK.size() - 1).abs) return; // caught before it reaches a traced frame
    String type = simpleName(ex.referenceType().name());
    String msg = detailMessage(ex);
    for (int k = STACK.size() - 1; k >= 0; k--) {
      Frame f = STACK.get(k);
      if (f.abs < catchAbs) break;
      int idx = n - f.abs;
      int line = idx >= 0 && idx < n ? frames.get(idx).location().lineNumber() : lastLine(f);
      long out = outBytes();
      Ev x = ev("exception", line, f, out);
      x.exType = type;
      x.exMessage = msg;
      if (msg == null) {
        try {
          ex.disableCollection();
          x.exObject = ex;
        } catch (Exception ignored) {
          // collected already
        }
      }
      if (f.abs == catchAbs) break; // this frame catches it and keeps running
      Ev r = ev("return", line, f, out);
      r.body = ",\"value\":null,\"type\":\"void\",\"unwound\":true";
      STACK.remove(k);
    }
  }

  static String detailMessage(ObjectReference ex) {
    if (DETAIL_MESSAGE == null) return null;
    try {
      Value v = ex.getValue(DETAIL_MESSAGE);
      return v instanceof StringReference s ? s.value() : null;
    } catch (Exception e) {
      return null;
    }
  }

  static void rememberTraceback(ObjectReference ex, List<StackFrame> frames) {
    if (TRACEBACKS.containsKey(ex.uniqueID())) return;
    StringBuilder sb = new StringBuilder();
    Integer line = null;
    int shown = 0;
    for (StackFrame sf : frames) {
      Location l = sf.location();
      String cls = l.declaringType().name();
      if (cls.equals(q(LAUNCH)) || cls.equals(q(DRIVER))) break;
      if (line == null && isUserClass(cls) && l.lineNumber() > 0) line = l.lineNumber();
      if (shown++ >= MAX_TB_FRAMES) continue;
      String src;
      try {
        src = l.sourceName() + ":" + l.lineNumber();
      } catch (AbsentInformationException e) {
        src = "Unknown Source";
      }
      sb.append("\tat ").append(cls).append('.').append(l.method().name()).append('(').append(src).append(")\n");
    }
    if (shown > MAX_TB_FRAMES) sb.append("\t... ").append(shown - MAX_TB_FRAMES).append(" more\n");
    TRACEBACKS.put(ex.uniqueID(), new String[] {sb.toString(), line == null ? "" : String.valueOf(line)});
  }

  static void onFail(ThreadReference th, ObjectReference ex) {
    if (ex == null) {
      setError("Throwable", "", "", null);
      return;
    }
    String full = ex.referenceType().name();
    String msg = invokeMessage(th, ex);
    if (msg == null) msg = detailMessage(ex);
    String[] tb = TRACEBACKS.get(ex.uniqueID());
    String head = "Exception in thread \"main\" " + full + (msg != null ? ": " + msg : "") + "\n";
    Integer line = tb != null && !tb[1].isEmpty() ? Integer.valueOf(tb[1]) : null;
    setError(simpleName(full), msg == null ? "" : msg, head + (tb != null ? tb[0] : ""), line);
  }

  /** Throwable.getMessage() run in the target, only once recording has stopped (no breakpoint can fire). */
  static String invokeMessage(ThreadReference th, ObjectReference ex) {
    try {
      List<Method> ms = ex.referenceType().methodsByName("getMessage", "()Ljava/lang/String;");
      if (ms.isEmpty()) return null;
      Value v = ex.invokeMethod(th, ms.get(0), List.of(), ObjectReference.INVOKE_SINGLE_THREADED);
      return v instanceof StringReference s ? s.value() : null;
    } catch (Exception e) {
      return null;
    }
  }

  /** Disables every request on the file's classes; the launcher hooks stay so the result is still collected. */
  static void stopRecording() {
    if (STOPPED) return;
    STOPPED = true;
    for (EventRequest r : USER_REQ) {
      try {
        ERM.deleteEventRequest(r);
      } catch (Exception ignored) {
        // VM gone
      }
    }
    USER_REQ.clear();
  }

  /* ───────── finishing ───────── */

  static void finish(ThreadReference th, boolean suspendedThread) {
    if (FINISHED) return;
    stopRecording();
    if (th != null && suspendedThread) {
      int filled = 0;
      for (Ev e : EVENTS) {
        if (e.exObject == null) continue;
        if (filled++ < 20) {
          String m = invokeMessage(th, e.exObject);
          if (m != null) e.exMessage = m;
        }
        try {
          e.exObject.enableCollection();
        } catch (Exception ignored) {
          // gone
        }
        e.exObject = null;
      }
    }
    readOutputs();
    FINISHED = true;
    try {
      writeTrace(true);
    } catch (IOException e) {
      throw new RuntimeException(e);
    }
  }

  static void onTimeout() {
    TIMED_OUT = true;
    try {
      VM.suspend();
    } catch (Exception ignored) {
      // gone
    }
    stopRecording();
    readOutputs();
    FINISHED = true;
    try {
      writeTrace(false);
    } catch (IOException ignored) {
      // nothing more to do
    }
    killProcess();
  }

  static void writeSnapshot() {
    try {
      readOutputs();
      writeTrace(false);
    } catch (Exception ignored) {
      // best effort
    }
  }

  static long outBytes() {
    if (OUT_REF == null || BAOS_COUNT == null) return 0;
    try {
      Value v = OUT_REF.getValue(BAOS_COUNT);
      return v instanceof IntegerValue iv ? iv.value() : 0;
    } catch (Exception e) {
      return 0;
    }
  }

  static void readOutputs() {
    if (OUT_REF != null) {
      byte[] b = readBaos(OUT_REF);
      if (b != null) {
        String s = new String(b, StandardCharsets.UTF_8);
        OUT_MAP = byteToCharMap(b);
        STDOUT = s.length() > CAP_TEXT ? s.substring(0, CAP_TEXT) : s;
      }
    }
    if (ERR_REF != null) {
      byte[] b = readBaos(ERR_REF);
      if (b != null) {
        String s = new String(b, StandardCharsets.UTF_8);
        STDERR = s.length() > CAP_TEXT ? s.substring(0, CAP_TEXT) : s;
      }
    }
  }

  static byte[] readBaos(ObjectReference baos) {
    try {
      int count = ((IntegerValue) baos.getValue(BAOS_COUNT)).value();
      ArrayReference buf = (ArrayReference) baos.getValue(BAOS_BUF);
      int n = Math.min(count, CAP_BYTES);
      byte[] out = new byte[n];
      if (n > 0) {
        List<Value> vals = buf.getValues(0, n);
        for (int i = 0; i < n; i++) out[i] = ((ByteValue) vals.get(i)).value();
      }
      return out;
    } catch (Exception e) {
      return null;
    }
  }

  /** map[k] = number of UTF-16 chars decoded from the first k bytes (UTF-8). */
  static int[] byteToCharMap(byte[] b) {
    int[] map = new int[b.length + 1];
    int chars = 0;
    int i = 0;
    while (i < b.length) {
      int c = b[i] & 0xff;
      int len = c < 0x80 ? 1 : c >= 0xf0 ? 4 : c >= 0xe0 ? 3 : c >= 0xc0 ? 2 : 1;
      if (i + len > b.length) len = b.length - i;
      for (int k = 0; k < len; k++) map[i + k] = chars;
      chars += len == 4 ? 2 : 1;
      i += len;
      map[i] = chars;
    }
    return map;
  }

  static int outChars(long bytes) {
    int k = (int) Math.min(bytes, OUT_MAP.length - 1);
    return Math.min(OUT_MAP[Math.max(0, k)], CAP_TEXT);
  }

  /* ════════════════════════════════════════════ values ════════════════════════════════════════════ */

  static String serTop(Value v) {
    String s;
    try {
      s = ser(v, 0);
    } catch (Exception e) {
      s = repr("<không ghi lại được: " + e.getClass().getSimpleName() + ">");
    }
    if (s.length() > MAX_VAR_CHARS) s = repr(v instanceof ObjectReference o ? simpleName(o.referenceType().name()) : "...");
    return s;
  }

  static String repr(String text) {
    return "{\"__repr__\":" + J.str(text) + "}";
  }

  static String ser(Value v, int d) {
    if (v == null) return "null";
    if (v instanceof PrimitiveValue p) return serPrim(p);
    if (v instanceof StringReference s) return serString(s);
    if (v instanceof ArrayReference a) return serArray(a, d);
    if (v instanceof ClassObjectReference c) return repr("class " + simpleName(c.reflectedType().name()));
    if (v instanceof ObjectReference o) return serObject(o, d);
    return repr(String.valueOf(v));
  }

  static String serPrim(PrimitiveValue p) {
    if (p instanceof BooleanValue b) return b.value() ? "true" : "false";
    if (p instanceof CharValue c) return J.str(String.valueOf(c.value()));
    if (p instanceof LongValue l) return serLong(l.value());
    if (p instanceof DoubleValue dv) return serFloat(dv.value(), Double.toString(dv.value()));
    if (p instanceof FloatValue fv) return serFloat(fv.value(), Float.toString(fv.value()));
    if (p instanceof IntegerValue || p instanceof ShortValue || p instanceof ByteValue) return Integer.toString(p.intValue());
    return J.str(String.valueOf(p));
  }

  static String serLong(long x) {
    return x >= -INT_LIMIT && x <= INT_LIMIT ? Long.toString(x) : "{\"__int__\":" + J.str(Long.toString(x)) + "}";
  }

  static String serFloat(double x, String text) {
    if (Double.isNaN(x)) return "{\"__float__\":\"NaN\"}";
    if (Double.isInfinite(x)) return "{\"__float__\":" + J.str(x > 0 ? "Infinity" : "-Infinity") + "}";
    if (x == Math.rint(x)) return "{\"__float__\":" + J.str(text) + "}";
    return text;
  }

  static String serText(String s) {
    if (s.length() > MAX_REPR) return "{\"__str__\":" + J.str(s.substring(0, MAX_REPR)) + ",\"n\":" + s.length() + "}";
    return J.str(s);
  }

  static String serString(StringReference s) {
    return IMMUTABLE_CACHE.computeIfAbsent(s, k -> serText(s.value()));
  }

  static String listJson(List<String> items, int n) {
    String body = "[" + String.join(",", items) + "]";
    return n > items.size() ? "{\"__list__\":" + body + ",\"n\":" + n + "}" : body;
  }

  static String serArray(ArrayReference a, int d) {
    int n = a.length();
    if (n > 0 && d >= MAX_DEPTH) return repr(simpleName(((ArrayType) a.referenceType()).componentTypeName()) + "[" + n + "]");
    int k = Math.min(n, MAX_LIST);
    List<String> items = new ArrayList<>(k);
    if (k > 0) for (Value x : a.getValues(0, k)) items.add(ser(x, d + 1));
    return listJson(items, n);
  }

  static Value[] fields(ObjectReference o, String... names) {
    ReferenceType rt = o.referenceType();
    List<Field> fs = new ArrayList<>();
    for (String n : names) {
      Field f = rt.fieldByName(n);
      if (f == null) return null;
      fs.add(f);
    }
    Map<Field, Value> m = o.getValues(fs);
    Value[] out = new Value[names.length];
    for (int i = 0; i < names.length; i++) out[i] = m.get(fs.get(i));
    return out;
  }

  static int intOf(Value v) {
    return v instanceof PrimitiveValue p ? p.intValue() : 0;
  }

  static boolean subclassOf(ReferenceType rt, String name) {
    if (!(rt instanceof ClassType)) return false;
    for (ClassType c = (ClassType) rt; c != null; c = c.superclass()) {
      if (c.name().equals(name)) return true;
    }
    return false;
  }

  static String serObject(ObjectReference o, int d) {
    ReferenceType rt = o.referenceType();
    String name = rt.name();
    switch (name) {
      case "java.lang.Integer", "java.lang.Long", "java.lang.Short", "java.lang.Byte", "java.lang.Double", "java.lang.Float",
          "java.lang.Boolean", "java.lang.Character" -> {
        return IMMUTABLE_CACHE.computeIfAbsent(o, k -> serPrim((PrimitiveValue) o.getValue(rt.fieldByName("value"))));
      }
      case "java.lang.StringBuilder", "java.lang.StringBuffer" -> {
        return builderJson(o);
      }
      default -> {
        // continue below
      }
    }
    if (name.contains("$$Lambda")) return repr("lambda");
    String coll = serCollection(o, name, d);
    if (coll != null) return coll;
    if (rt instanceof ClassType ct && subclassOf(ct, "java.lang.Enum")) {
      Value[] f = fields(o, "name");
      return repr(f != null && f[0] instanceof StringReference s ? s.value() : simpleName(name));
    }
    if (subclassOf(rt, "java.lang.Throwable")) {
      String msg = detailMessage(o);
      return "{\"__obj__\":" + J.str(simpleName(name)) + ",\"attrs\":{\"message\":" + (msg == null ? "null" : serText(msg)) + "}}";
    }
    boolean jdk = name.startsWith("java.") || name.startsWith("javax.") || name.startsWith("jdk.") || name.startsWith("sun.")
        || name.startsWith("com.sun.");
    if (jdk && !name.startsWith("java.time.")) return repr(simpleName(name));
    if (d >= MAX_DEPTH) return repr(simpleName(name));
    List<Field> fs = new ArrayList<>();
    for (Field f : rt.allFields()) {
      if (f.isStatic() || f.isSynthetic()) continue;
      fs.add(f);
      if (fs.size() >= MAX_ATTRS) break;
    }
    Map<Field, Value> vals = fs.isEmpty() ? Map.of() : o.getValues(fs);
    StringBuilder sb = new StringBuilder("{\"__obj__\":").append(J.str(simpleName(name))).append(",\"attrs\":{");
    boolean first = true;
    for (Field f : fs) {
      if (!first) sb.append(',');
      first = false;
      sb.append(J.str(f.name())).append(':').append(ser(vals.get(f), d + 1));
    }
    return sb.append("}}").toString();
  }

  static String builderJson(ObjectReference o) {
    Value[] f = fields(o, "value", "count");
    if (f == null || !(f[0] instanceof ArrayReference arr)) return J.str("");
    int count = intOf(f[1]);
    Value[] coder = fields(o, "coder");
    boolean utf16 = coder != null && intOf(coder[0]) == 1;
    boolean charArray = ((ArrayType) arr.referenceType()).componentTypeName().equals("char");
    int chars = Math.min(count, MAX_REPR);
    int need = Math.min(charArray ? chars : utf16 ? chars * 2 : chars, arr.length());
    List<Value> vals = need > 0 ? arr.getValues(0, need) : List.of();
    StringBuilder sb = new StringBuilder();
    if (charArray) {
      for (Value v : vals) sb.append(((CharValue) v).value());
    } else if (utf16) {
      boolean little = java.nio.ByteOrder.nativeOrder() == java.nio.ByteOrder.LITTLE_ENDIAN;
      for (int i = 0; i + 1 < vals.size(); i += 2) {
        int a = ((ByteValue) vals.get(i)).value() & 0xff, b = ((ByteValue) vals.get(i + 1)).value() & 0xff;
        sb.append((char) (little ? (b << 8 | a) : (a << 8 | b)));
      }
    } else {
      for (Value v : vals) sb.append((char) (((ByteValue) v).value() & 0xff));
    }
    if (count > MAX_REPR) return "{\"__str__\":" + J.str(sb.toString()) + ",\"n\":" + count + "}";
    return J.str(sb.toString());
  }

  /** Contents of the common java.util collections, read from their fields (no code runs in the target). */
  static String serCollection(ObjectReference o, String name, int d) {
    if (!name.startsWith("java.util.")) return null;
    List<Value> items = new ArrayList<>();
    int n;
    switch (name) {
      case "java.util.ArrayList" -> {
        Value[] f = fields(o, "elementData", "size");
        if (f == null) return null;
        n = intOf(f[1]);
        arrayItems(f[0], 0, n, items);
      }
      case "java.util.Vector", "java.util.Stack" -> {
        Value[] f = fields(o, "elementData", "elementCount");
        if (f == null) return null;
        n = intOf(f[1]);
        arrayItems(f[0], 0, n, items);
      }
      case "java.util.Arrays$ArrayList" -> {
        Value[] f = fields(o, "a");
        if (f == null || !(f[0] instanceof ArrayReference a)) return null;
        n = a.length();
        arrayItems(a, 0, n, items);
      }
      case "java.util.PriorityQueue" -> {
        Value[] f = fields(o, "queue", "size");
        if (f == null) return null;
        n = intOf(f[1]);
        arrayItems(f[0], 0, n, items);
      }
      case "java.util.ArrayDeque" -> {
        Value[] f = fields(o, "elements", "head", "tail");
        if (f == null || !(f[0] instanceof ArrayReference a)) return null;
        int cap = a.length(), head = intOf(f[1]), tail = intOf(f[2]);
        n = cap == 0 ? 0 : ((tail - head) % cap + cap) % cap;
        int k = Math.min(n, MAX_LIST);
        if (k > 0) {
          List<Value> all = a.getValues();
          for (int i = 0; i < k; i++) items.add(all.get((head + i) % cap));
        }
      }
      case "java.util.LinkedList" -> {
        Value[] f = fields(o, "first", "size");
        if (f == null) return null;
        n = intOf(f[1]);
        Value node = f[0];
        while (node instanceof ObjectReference nr && items.size() < MAX_LIST) {
          Value[] nf = fields(nr, "item", "next");
          if (nf == null) break;
          items.add(nf[0]);
          node = nf[1];
        }
      }
      case "java.util.ImmutableCollections$ListN", "java.util.ImmutableCollections$SetN" -> {
        Value[] f = fields(o, "elements");
        if (f == null || !(f[0] instanceof ArrayReference a)) return null;
        List<Value> all = a.length() > 0 ? a.getValues() : List.of();
        for (Value v : all) if (v != null || name.endsWith("ListN")) items.add(v);
        n = items.size();
        if (items.size() > MAX_LIST) items = items.subList(0, MAX_LIST);
        return name.endsWith("SetN") ? setJson(items, n, d) : listOf(items, n, d);
      }
      case "java.util.ImmutableCollections$List12", "java.util.ImmutableCollections$Set12" -> {
        Value[] f = fields(o, "e0", "e1");
        if (f == null) return null;
        items.add(f[0]);
        if (f[1] != null && !(f[1] instanceof ObjectReference e1 && e1.referenceType().name().equals("java.lang.Object"))) items.add(f[1]);
        n = items.size();
        return name.endsWith("Set12") ? setJson(items, n, d) : listOf(items, n, d);
      }
      case "java.util.Collections$EmptyList" -> {
        return "[]";
      }
      case "java.util.Collections$EmptySet" -> {
        return "{\"__set__\":[]}";
      }
      case "java.util.Collections$EmptyMap" -> {
        return "{}";
      }
      case "java.util.Collections$SingletonList" -> {
        Value[] f = fields(o, "element");
        if (f == null) return null;
        List<Value> one = new ArrayList<>();
        one.add(f[0]);
        return listOf(one, 1, d);
      }
      case "java.util.HashSet", "java.util.LinkedHashSet" -> {
        Value[] f = fields(o, "map");
        if (f == null || !(f[0] instanceof ObjectReference m)) return null;
        List<Value[]> entries = new ArrayList<>();
        int size = mapEntries(m, entries);
        List<Value> keys = new ArrayList<>();
        for (Value[] e : entries) keys.add(e[0]);
        return size < 0 ? null : setJson(keys, size, d);
      }
      case "java.util.TreeSet" -> {
        Value[] f = fields(o, "m");
        if (f == null || !(f[0] instanceof ObjectReference m)) return null;
        List<Value[]> entries = new ArrayList<>();
        int size = mapEntries(m, entries);
        List<Value> keys = new ArrayList<>();
        for (Value[] e : entries) keys.add(e[0]);
        return size < 0 ? null : setJson(keys, size, d);
      }
      case "java.util.HashMap", "java.util.LinkedHashMap", "java.util.TreeMap", "java.util.ImmutableCollections$Map1",
          "java.util.ImmutableCollections$MapN" -> {
        List<Value[]> entries = new ArrayList<>();
        int size = mapEntries(o, entries);
        return size < 0 ? null : dictJson(entries, size, d);
      }
      case "java.util.HashMap$Node", "java.util.LinkedHashMap$Entry", "java.util.TreeMap$Entry", "java.util.AbstractMap$SimpleEntry",
          "java.util.AbstractMap$SimpleImmutableEntry", "java.util.KeyValueHolder" -> {
        Value[] f = fields(o, "key", "value");
        if (f == null) return null;
        if (d >= MAX_DEPTH) return repr(simpleName(name));
        return "{\"__tuple__\":[" + ser(f[0], d + 1) + "," + ser(f[1], d + 1) + "]}";
      }
      default -> {
        if (name.startsWith("java.util.Collections$Unmodifiable") || name.startsWith("java.util.Collections$Synchronized")) {
          Value[] f = fields(o, name.endsWith("Map") ? "m" : "c");
          if (f == null || !(f[0] instanceof ObjectReference inner)) return null;
          return ser(inner, d);
        }
        return null;
      }
    }
    return listOf(items, n, d);
  }

  static void arrayItems(Value arr, int from, int n, List<Value> out) {
    if (!(arr instanceof ArrayReference a)) return;
    int k = Math.min(Math.min(n, MAX_LIST), a.length());
    if (k > 0) out.addAll(a.getValues(from, k));
  }

  static String listOf(List<Value> items, int n, int d) {
    if (n > 0 && d >= MAX_DEPTH) return repr("[" + n + " phần tử]");
    List<String> s = new ArrayList<>();
    for (Value v : items) s.add(ser(v, d + 1));
    return listJson(s, n);
  }

  static String setJson(List<Value> items, int n, int d) {
    if (n > 0 && d >= MAX_DEPTH) return repr("{" + n + " phần tử}");
    List<String> s = new ArrayList<>();
    for (Value v : items) {
      if (s.size() >= MAX_SET) break;
      s.add(ser(v, d + 1));
    }
    return "{\"__set__\":[" + String.join(",", s) + "]" + (n > s.size() ? ",\"n\":" + n : "") + "}";
  }

  static boolean plainKey(String k) {
    if (k.startsWith("__")) return false;
    if (k.length() <= 10 && k.matches("0|[1-9][0-9]*")) return false;
    return true;
  }

  static String dictJson(List<Value[]> entries, int n, int d) {
    if (n > 0 && d >= MAX_DEPTH) return repr("{" + n + " cặp}");
    boolean plain = n <= MAX_DICT;
    for (Value[] e : entries) {
      if (!(e[0] instanceof StringReference s) || !plainKey(s.value())) {
        plain = false;
        break;
      }
    }
    StringBuilder sb = new StringBuilder();
    if (plain) {
      sb.append('{');
      for (Value[] e : entries) {
        if (sb.length() > 1) sb.append(',');
        sb.append(J.str(((StringReference) e[0]).value())).append(':').append(ser(e[1], d + 1));
      }
      return sb.append('}').toString();
    }
    sb.append("{\"__dict__\":[");
    boolean first = true;
    for (Value[] e : entries) {
      if (!first) sb.append(',');
      first = false;
      sb.append('[').append(ser(e[0], d + 1)).append(',').append(ser(e[1], d + 1)).append(']');
    }
    sb.append(']');
    if (n > entries.size()) sb.append(",\"n\":").append(n);
    return sb.append('}').toString();
  }

  /** Fills (key, value) pairs in iteration order; returns the size, or -1 when the layout is unknown. */
  static int mapEntries(ObjectReference m, List<Value[]> out) {
    String name = m.referenceType().name();
    switch (name) {
      case "java.util.LinkedHashMap" -> {
        Value[] f = fields(m, "head", "size");
        if (f == null) return -1;
        Value node = f[0];
        while (node instanceof ObjectReference nr && out.size() < MAX_DICT) {
          Value[] nf = fields(nr, "key", "value", "after");
          if (nf == null) break;
          out.add(new Value[] {nf[0], nf[1]});
          node = nf[2];
        }
        return intOf(f[1]);
      }
      case "java.util.HashMap" -> {
        Value[] f = fields(m, "table", "size");
        if (f == null) return -1;
        if (f[0] instanceof ArrayReference table && table.length() > 0) {
          for (Value b : table.getValues()) {
            Value node = b;
            while (node instanceof ObjectReference nr && out.size() < MAX_DICT) {
              Value[] nf = fields(nr, "key", "value", "next");
              if (nf == null) break;
              out.add(new Value[] {nf[0], nf[1]});
              node = nf[2];
            }
            if (out.size() >= MAX_DICT) break;
          }
        }
        return intOf(f[1]);
      }
      case "java.util.TreeMap" -> {
        Value[] f = fields(m, "root", "size");
        if (f == null) return -1;
        inOrder(f[0], out, 0);
        return intOf(f[1]);
      }
      case "java.util.ImmutableCollections$Map1" -> {
        Value[] f = fields(m, "k0", "v0");
        if (f == null) return -1;
        out.add(new Value[] {f[0], f[1]});
        return 1;
      }
      case "java.util.ImmutableCollections$MapN" -> {
        Value[] f = fields(m, "table", "size");
        if (f == null || !(f[0] instanceof ArrayReference t)) return -1;
        List<Value> all = t.length() > 0 ? t.getValues() : List.of();
        for (int i = 0; i + 1 < all.size() && out.size() < MAX_DICT; i += 2) {
          if (all.get(i) != null) out.add(new Value[] {all.get(i), all.get(i + 1)});
        }
        return intOf(f[1]);
      }
      default -> {
        return -1;
      }
    }
  }

  static void inOrder(Value node, List<Value[]> out, int depth) {
    if (!(node instanceof ObjectReference nr) || out.size() >= MAX_DICT || depth > 64) return;
    Value[] f = fields(nr, "key", "value", "left", "right");
    if (f == null) return;
    inOrder(f[2], out, depth + 1);
    if (out.size() < MAX_DICT) out.add(new Value[] {f[0], f[1]});
    inOrder(f[3], out, depth + 1);
  }

  static String simpleName(String binary) {
    if (binary == null) return "";
    String s = binary;
    String dims = "";
    while (s.endsWith("[]")) {
      dims += "[]";
      s = s.substring(0, s.length() - 2);
    }
    if (s.contains("$$Lambda")) return "lambda" + dims;
    int dot = s.lastIndexOf('.');
    if (dot >= 0) s = s.substring(dot + 1);
    int dollar = s.lastIndexOf('$');
    if (dollar >= 0 && dollar + 1 < s.length() && !Character.isDigit(s.charAt(dollar + 1))) s = s.substring(dollar + 1);
    return s + dims;
  }

  static String typeOf(Value v, String declared) {
    if (v == null) return declared == null ? "null" : simpleName(declared);
    if (v instanceof PrimitiveValue) return v.type().name();
    if (v instanceof ObjectReference o) return simpleName(o.referenceType().name());
    return simpleName(v.type().name());
  }

  /* ════════════════════════════════════════════ output ════════════════════════════════════════════ */

  static synchronized void writeTrace(boolean fin) throws IOException {
    StringBuilder sb = new StringBuilder(1 << 16);
    sb.append("{\"v\":1,\"tool\":\"mira\",\"lang\":\"java\"");
    sb.append(",\"file\":").append(J.str(TARGET_FILE));
    sb.append(",\"created\":").append(J.str(new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss").format(new Date())));
    sb.append(",\"java\":").append(J.str(JAVA_VERSION));
    List<String> focus = new ArrayList<>();
    if (USER_FOCUS.isEmpty()) {
      focus.addAll(DECLARED);
      if (SCRIPT) focus.add("<clinit>");
    } else {
      focus.addAll(new TreeSet<>(USER_FOCUS));
    }
    sb.append(",\"focus\":").append(J.arr(focus));
    sb.append(",\"truncated\":").append(TRUNCATED);
    sb.append(",\"stdout\":").append(J.str(STDOUT));
    String err = STDERR;
    if (EVENTS.isEmpty() && ERROR == null) {
      synchronized (JVM_ERR) {
        if (JVM_ERR.length() > 0) err = err + JVM_ERR;
      }
    }
    sb.append(",\"stderr\":").append(J.str(err));
    sb.append(",\"lines\":{");
    boolean first = true;
    for (Map.Entry<Integer, Integer> e : LINE_HITS.entrySet()) {
      if (!first) sb.append(',');
      first = false;
      sb.append('"').append(e.getKey()).append("\":").append(e.getValue());
    }
    sb.append('}');
    sb.append(",\"source\":").append(J.arr(SOURCE_LINES));
    sb.append(",\"stats\":{\"events\":").append(EVENTS.size()).append(",\"lineEvents\":").append(LINE_COUNT)
        .append(",\"elapsedMs\":").append(System.currentTimeMillis() - T0).append('}');
    if (CALL != null) sb.append(",\"call\":").append(J.str(CALL));
    if (SCRIPT) sb.append(",\"script\":true");
    if (P.get("lab") != null) sb.append(",\"lab\":").append(J.any(P.get("lab")));
    if (NAME != null) sb.append(",\"name\":").append(J.str(NAME));
    if (!CLASSPATH.isEmpty()) sb.append(",\"classpath\":").append(J.arr(CLASSPATH));
    if (TRACER_ERROR != null) sb.append(",\"tracerError\":").append(J.str(TRACER_ERROR));
    if (!fin) sb.append(",\"incomplete\":true");
    if (TIMED_OUT) sb.append(",\"timedOut\":true");
    if (RESULT_JSON != null) sb.append(",\"resultValue\":").append(RESULT_JSON);
    if (ERROR != null) sb.append(",\"error\":").append(J.any(ERROR));
    sb.append(",\"steps\":[");
    for (int i = 0; i < EVENTS.size(); i++) {
      Ev e = EVENTS.get(i);
      if (i > 0) sb.append(',');
      sb.append("{\"i\":").append(i).append(",\"ev\":\"").append(e.kind).append("\",\"line\":").append(e.line)
          .append(",\"func\":").append(J.str(e.func)).append(",\"depth\":").append(e.depth).append(",\"fid\":").append(e.fid);
      if (e.kind.equals("exception")) {
        String m = e.exMessage == null ? "" : e.exMessage;
        sb.append(",\"type\":").append(J.str(e.exType)).append(",\"message\":").append(J.str(m.length() > 300 ? m.substring(0, 300) : m));
      } else {
        sb.append(e.body);
      }
      sb.append(",\"out\":").append(outChars(e.outBytes)).append('}');
    }
    sb.append("]}");
    Path out = Paths.get(OUT_PATH);
    Path tmp = Paths.get(OUT_PATH + ".tmp");
    Files.writeString(tmp, sb, StandardCharsets.UTF_8);
    Files.move(tmp, out, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
  }

  /* ───────── minimal JSON ───────── */

  static final class J {
    static String str(String s) {
      if (s == null) return "null";
      StringBuilder sb = new StringBuilder(s.length() + 2).append('"');
      for (int i = 0; i < s.length(); i++) {
        char c = s.charAt(i);
        switch (c) {
          case '"' -> sb.append("\\\"");
          case '\\' -> sb.append("\\\\");
          case '\n' -> sb.append("\\n");
          case '\r' -> sb.append("\\r");
          case '\t' -> sb.append("\\t");
          default -> {
            if (c < 0x20 || Character.isSurrogate(c) && !validSurrogate(s, i)) sb.append(String.format("\\u%04x", (int) c));
            else sb.append(c);
          }
        }
      }
      return sb.append('"').toString();
    }

    static boolean validSurrogate(String s, int i) {
      char c = s.charAt(i);
      if (Character.isHighSurrogate(c)) return i + 1 < s.length() && Character.isLowSurrogate(s.charAt(i + 1));
      return i > 0 && Character.isHighSurrogate(s.charAt(i - 1));
    }

    static String arr(List<String> xs) {
      StringBuilder sb = new StringBuilder("[");
      for (int i = 0; i < xs.size(); i++) {
        if (i > 0) sb.append(',');
        sb.append(str(xs.get(i)));
      }
      return sb.append(']').toString();
    }

    @SuppressWarnings("unchecked")
    static String any(Object o) {
      if (o == null) return "null";
      if (o instanceof String s) return str(s);
      if (o instanceof Boolean || o instanceof Integer || o instanceof Long) return o.toString();
      if (o instanceof Number n) return n.doubleValue() == Math.rint(n.doubleValue()) ? Long.toString(n.longValue()) : n.toString();
      if (o instanceof Map) {
        StringBuilder sb = new StringBuilder("{");
        for (Map.Entry<String, Object> e : ((Map<String, Object>) o).entrySet()) {
          if (sb.length() > 1) sb.append(',');
          sb.append(str(e.getKey())).append(':').append(any(e.getValue()));
        }
        return sb.append('}').toString();
      }
      if (o instanceof List) {
        StringBuilder sb = new StringBuilder("[");
        for (Object x : (List<Object>) o) {
          if (sb.length() > 1) sb.append(',');
          sb.append(any(x));
        }
        return sb.append(']').toString();
      }
      return str(o.toString());
    }
  }

  static final class JsonReader {
    final String s;
    int i;

    JsonReader(String s) {
      this.s = s;
    }

    Object read() {
      ws();
      char c = s.charAt(i);
      if (c == '{') {
        i++;
        Map<String, Object> m = new LinkedHashMap<>();
        ws();
        if (s.charAt(i) == '}') {
          i++;
          return m;
        }
        while (true) {
          ws();
          String k = (String) read();
          ws();
          i++; // :
          m.put(k, read());
          ws();
          if (s.charAt(i++) == '}') return m;
        }
      }
      if (c == '[') {
        i++;
        List<Object> l = new ArrayList<>();
        ws();
        if (s.charAt(i) == ']') {
          i++;
          return l;
        }
        while (true) {
          l.add(read());
          ws();
          if (s.charAt(i++) == ']') return l;
        }
      }
      if (c == '"') {
        i++;
        StringBuilder sb = new StringBuilder();
        while (true) {
          char ch = s.charAt(i++);
          if (ch == '"') return sb.toString();
          if (ch != '\\') {
            sb.append(ch);
            continue;
          }
          char e = s.charAt(i++);
          switch (e) {
            case 'n' -> sb.append('\n');
            case 'r' -> sb.append('\r');
            case 't' -> sb.append('\t');
            case 'b' -> sb.append('\b');
            case 'f' -> sb.append('\f');
            case 'u' -> {
              sb.append((char) Integer.parseInt(s.substring(i, i + 4), 16));
              i += 4;
            }
            default -> sb.append(e);
          }
        }
      }
      if (s.startsWith("true", i)) {
        i += 4;
        return Boolean.TRUE;
      }
      if (s.startsWith("false", i)) {
        i += 5;
        return Boolean.FALSE;
      }
      if (s.startsWith("null", i)) {
        i += 4;
        return null;
      }
      int st = i;
      while (i < s.length() && "+-0123456789.eE".indexOf(s.charAt(i)) >= 0) i++;
      return Double.parseDouble(s.substring(st, i));
    }

    void ws() {
      while (i < s.length() && Character.isWhitespace(s.charAt(i))) i++;
    }
  }
}
