-keepattributes LineNumberTable,SourceFile,Exceptions,Signature,Deprecated,*Annotation*,InnerClasses,EnclosingMethod

-keep class io.github.libxposed.api.** { *; }
-dontwarn io.github.libxposed.api.**

-keep class com.virtualstage.hook.VirtualStageModule {
    public <init>(...);
    <methods>;
}

-keep class com.virtualstage.daemon.StageDaemon {
    public static void main(java.lang.String[]);
    <methods>;
}

-keep class com.virtualstage.model.** { *; }
-keep class com.virtualstage.util.SuHelper { *; }
-keep class com.virtualstage.ui.MainViewModel {
    public <init>(android.app.Application);
}
-keep class com.virtualstage.receiver.BootCompletedReceiver { *; }

-dontwarn androidx.compose.**

# MCP server, tools and accessibility bridge are reached through the manifest,
# reflection-free but kept explicit so R8 does not rename tool schema holders.
-keep class com.virtualstage.mcp.** { *; }
