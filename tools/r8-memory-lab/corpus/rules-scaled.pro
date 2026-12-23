-keep class bench.C000000 {
    public static void run();
}
-keep class bench.corpus.app.CorpusEntry {
    public static java.lang.String run(java.lang.String);
}
-keep @androidx.annotation.Keep class * {
    *;
}
-keep,allowobfuscation class bench.corpus.adapters.RetainedButObfuscatable {
    <init>();
    java.lang.String format(java.lang.String);
}
-keepattributes *Annotation*
-keepattributes Signature