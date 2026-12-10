/**
 * The Java tracer. `mira_record` writes this source to a temp folder as MiraJavaTracer.java next to a params.json
 * and runs `java MiraJavaTracer.java params.json` (single-file source mode); the helper compiles the learner's
 * file with debug info, runs it in a second JVM under JDI and writes the trace JSON to params["out"].
 * The text comes from src/MiraJavaTracer.java through the `virtual:java-tracer` module of scripts/build.mjs.
 */
import source from "virtual:java-tracer";

export const TRACER_JAVA: string = source;

/** Flags of the helper JVM: quick start, small footprint, UTF-8 everywhere. */
export const JAVA_HELPER_FLAGS = [
  "-XX:+UseSerialGC",
  "-XX:TieredStopAtLevel=1",
  "-XX:-UsePerfData",
  "-Xshare:auto",
  "-Dfile.encoding=UTF-8",
  "-Dstdout.encoding=UTF-8",
  "-Dstderr.encoding=UTF-8",
];
