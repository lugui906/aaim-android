package com.chinai3.android.agent

/**
 * JDK 新 API 的手工降级入口。
 *
 * 这些方法都是「编译期合法、运行时 NoSuchMethodError」的那一类：Android 的
 * java.lang 是按 API 级别长出来的，jar 却是按 Java 17 编译的。
 *
 * 它们不是给人直接调用的——[com.chinai3.android] 的构建脚本会把第三方 jar 里
 * 的原始调用改写成指向这里（见 app/build.gradle.kts 里的 patchStringFormatted），
 * 因为这类调用点分散在 langchain4j 内部，改不动源码，只能在字节码层面兜。
 *
 * 改写的等价性：
 *   sb.isEmpty()        ==  sb.length() == 0
 */
object ApiShim {

    /**
     * `CharSequence.isEmpty()` 是 API 35（Android 15）才有的。
     *
     * StringBuilder / StringBuffer 继承了它，而 langchain4j 的 SSE 解析器
     * （DefaultServerSentEventParser）把它用在每一行 SSE 上——所以 Android 12
     * 上一发消息就崩在 OkHttp 的 dispatcher 线程里：
     *   NoSuchMethodError: No virtual method isEmpty()Z in class Ljava/lang/StringBuilder;
     *
     * 保留原语义：传 null 照样 NPE（Kotlin 的非空参数会插 Intrinsics 检查）。
     */
    @JvmStatic
    fun isEmpty(cs: CharSequence): Boolean = cs.length == 0
}
