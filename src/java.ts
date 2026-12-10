import { spawnSync } from "node:child_process";
import { existsSync, readdirSync, statSync } from "node:fs";
import { homedir } from "node:os";
import { delimiter, isAbsolute, join, resolve } from "node:path";

/** The JDK that runs the Java tracer (MiraJavaTracer.java) and, through it, the learner's program. */
export interface JavaCmd {
  cmd: string;
  label: string;
  /** java.version, e.g. "25" or "17.0.12" */
  version: string;
  /** feature release, e.g. 25 */
  feature: number;
  /** java.home of that JDK (its bin/ folder holds javac and jar) */
  home: string;
}

export const MIN_JAVA = 17;

let cached: JavaCmd | undefined;
let cachedKey = "";

interface Probe {
  version: string;
  feature: number;
  home: string;
  jdi: boolean;
  compiler: boolean;
}

function probe(cmd: string): Probe | undefined {
  try {
    // -XshowSettings prints the properties on stderr; --list-modules prints the modules on stdout and exits.
    const r = spawnSync(cmd, ["-XshowSettings:properties", "--list-modules"], { encoding: "utf8", timeout: 20_000, windowsHide: true });
    if (r.status !== 0) return undefined;
    const props = `${r.stderr ?? ""}\n${r.stdout ?? ""}`;
    const version = /^\s*java\.version = (\S+)/m.exec(props)?.[1];
    const spec = /^\s*java\.specification\.version = (\S+)/m.exec(props)?.[1];
    const home = /^\s*java\.home = (.+)$/m.exec(props)?.[1]?.trim() ?? "";
    if (!version || !spec) return undefined;
    const feature = spec.startsWith("1.") ? Number(spec.slice(2)) : Number.parseInt(spec, 10);
    const mods = String(r.stdout ?? "");
    return { version, feature, home, jdi: /^jdk\.jdi@/m.test(mods), compiler: /^jdk\.compiler@/m.test(mods) };
  } catch {
    return undefined;
  }
}

function problem(label: string, p: Probe): string | undefined {
  if (!Number.isFinite(p.feature) || p.feature < MIN_JAVA) return `${label} là Java ${p.version}; Mira cần JDK ${MIN_JAVA} trở lên.`;
  if (!p.jdi || !p.compiler) return `${label} là Java ${p.version} nhưng thiếu mô-đun jdk.jdi hoặc jdk.compiler (đây là JRE): cần cài JDK đầy đủ.`;
  return undefined;
}

/** MIRA_JAVA -> JAVA_HOME/bin/java -> `java` on PATH. Needs a JDK 17+ with jdk.jdi and jdk.compiler. */
export function resolveJava(): JavaCmd {
  const key = `${process.env.MIRA_JAVA ?? ""}|${process.env.JAVA_HOME ?? ""}|${process.env.PATH ?? ""}`;
  if (cached && cachedKey === key) return cached;
  const exe = process.platform === "win32" ? "java.exe" : "java";

  const fromEnv = process.env.MIRA_JAVA?.trim();
  if (fromEnv) {
    const p = probe(fromEnv);
    if (!p) throw new Error(`MIRA_JAVA="${fromEnv}" không chạy được Java. Kiểm tra lại đường dẫn tới ${exe} của JDK.`);
    const why = problem(`MIRA_JAVA="${fromEnv}"`, p);
    if (why) throw new Error(why);
    cached = { cmd: fromEnv, label: fromEnv, version: p.version, feature: p.feature, home: p.home };
    cachedKey = key;
    return cached;
  }

  const candidates: Array<{ cmd: string; label: string }> = [];
  const home = process.env.JAVA_HOME?.trim();
  if (home) {
    const c = join(home, "bin", exe);
    if (existsSync(c)) candidates.push({ cmd: c, label: `JAVA_HOME (${c})` });
  }
  candidates.push({ cmd: "java", label: "java trên PATH" });
  const problems: string[] = [];
  for (const c of candidates) {
    const p = probe(c.cmd);
    if (!p) continue;
    const why = problem(c.label, p);
    if (why) {
      problems.push(why);
      continue;
    }
    cached = { ...c, version: p.version, feature: p.feature, home: p.home };
    cachedKey = key;
    return cached;
  }
  if (problems.length) throw new Error(`${problems.join(" ")} Đặt biến môi trường MIRA_JAVA trỏ tới ${exe} của một JDK ${MIN_JAVA}+.`);
  throw new Error(
    `Không tìm thấy Java. Cài JDK ${MIN_JAVA} trở lên rồi thêm vào PATH, hoặc đặt JAVA_HOME / MIRA_JAVA (đường dẫn tới ${exe}).`,
  );
}

const MAVEN_COORD = /^([\w.-]+):([\w.-]+):([\w.-]+)$/;

/**
 * Turns the `classpath` option into absolute paths that exist. Each entry is a jar or folder (relative to the
 * traced file's folder), `folder/*` (every jar in the folder), or a Maven coordinate `group:artifact:version`
 * resolved in the local repository (~/.m2/repository, or MIRA_M2_REPO).
 */
export function resolveClasspath(raw: string | string[] | undefined, baseDir: string): { entries: string[]; errors: string[] } {
  const entries: string[] = [];
  const errors: string[] = [];
  if (raw === undefined) return { entries, errors };
  // A string is split like java -cp; list items too on Windows (";" never appears in a Maven coordinate).
  const list = (Array.isArray(raw) ? raw.flatMap((s) => (delimiter === ";" ? s.split(";") : [s])) : raw.split(delimiter))
    .map((s) => s.trim())
    .filter((s) => s.length > 0);
  const repo = process.env.MIRA_M2_REPO?.trim() || join(homedir(), ".m2", "repository");
  const add = (p: string) => {
    if (!entries.includes(p)) entries.push(p);
  };
  for (const item of list) {
    const coord = MAVEN_COORD.exec(item);
    if (coord && !/^[A-Za-z]$/.test(coord[1] as string)) {
      const [, group, artifact, version] = coord as unknown as [string, string, string, string];
      const jar = join(repo, ...group.split("."), artifact, version, `${artifact}-${version}.jar`);
      if (existsSync(jar)) add(jar);
      else errors.push(`${item}: không có ${jar} (tải về bằng Maven/Gradle trước, Mira không tự tải).`);
      continue;
    }
    const wild = /[\\/]\*$/.test(item) || item === "*";
    const path = resolve(baseDir, wild ? item.replace(/[\\/]?\*$/, "") || "." : item);
    if (wild) {
      let jars: string[] = [];
      try {
        jars = readdirSync(path)
          .filter((f) => /\.jar$/i.test(f))
          .sort()
          .map((f) => join(path, f));
      } catch {
        errors.push(`${item}: không đọc được thư mục ${path}.`);
        continue;
      }
      if (!jars.length) errors.push(`${item}: thư mục ${path} không có tệp .jar nào.`);
      jars.forEach(add);
      continue;
    }
    if (!existsSync(path)) {
      errors.push(`${item}: không tìm thấy ${isAbsolute(item) ? item : path}.`);
      continue;
    }
    const st = statSync(path);
    if (st.isFile() && !/\.(jar|zip)$/i.test(path)) {
      errors.push(`${item}: chỉ nhận thư mục, tệp .jar/.zip hoặc toạ độ Maven group:artifact:version.`);
      continue;
    }
    add(path);
  }
  return { entries, errors };
}
