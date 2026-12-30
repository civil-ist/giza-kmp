# R8 for the release and benchmark builds (docs/android-performance.md, Phase 1.1).
#
# The point is optimisation -- inlining, devirtualisation, dead-code removal in Compose and the
# app -- not a smaller or obscured APK, so names are kept: much of what this app links reads
# classes by name (kotlinx serialization, kaml, JNI registration, ServiceLoader), and a name
# kept is a whole class of crash that cannot happen.
-dontobfuscate

-keepattributes *Annotation*,Signature,InnerClasses,EnclosingMethod,Exceptions,SourceFile,LineNumberTable
-keepattributes RuntimeVisibleAnnotations,RuntimeVisibleParameterAnnotations,AnnotationDefault
-keep class kotlin.Metadata { *; }

# Native code calls back into these by name, which R8 cannot see.
-keep class org.webrtc.** { *; }
-keep class fr.acinq.secp256k1.** { *; }
-keep class ac.cinema.libtorrent.** { *; }
-keepclasseswithmembernames,includedescriptorclasses class * { native <methods>; }

# Cryptography and protocol libraries: their state is serialised and restored, and a field
# removed or a class merged is a key that no longer reads back. Kept whole.
-keep class com.vitorpamplona.** { *; }
-keep class fr.acinq.** { *; }
-keep class mobi.giza.compose.database.model.** { *; }

# kotlinx serialization: the generated serializers and the companions that find them.
-keepclassmembers @kotlinx.serialization.Serializable class ** {
    static ** Companion;
    *** Companion;
    kotlinx.serialization.KSerializer serializer(...);
}
-keepclasseswithmembers class ** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class **$$serializer { *; }

# Ktor and Coil find engines and fetchers through ServiceLoader.
-keep class * implements io.ktor.client.HttpClientEngineContainer { *; }
-keep class io.ktor.** { *; }
# `-keep`, not `-keepnames`: the latter still lets shrinking remove a target nothing references but
# the loader, and the loader builds each one through its no-argument constructor.
-keep class * implements coil3.util.FetcherServiceLoaderTarget { <init>(); }
-keep class * implements coil3.util.DecoderServiceLoaderTarget { <init>(); }

# Optional and JVM-only classes these libraries reference but Android does not have.
-dontwarn org.slf4j.**
-dontwarn java.lang.management.**
-dontwarn javax.naming.**
-dontwarn org.ietf.jgss.**
-dontwarn reactor.blockhound.**
-dontwarn io.netty.**
-dontwarn org.bouncycastle.**
-dontwarn org.conscrypt.**
-dontwarn org.openjsse.**
-dontwarn com.typesafe.config.**
