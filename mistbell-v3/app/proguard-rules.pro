

# LiteRT 反射调用（EraAnimeCutout）：保留解释器与张量接口，避免 R8 裁剪/改名
-keep class org.tensorflow.lite.Interpreter { *; }
-keep class org.tensorflow.lite.Tensor { *; }
-keep class org.tensorflow.lite.Interpreter$Options { *; }
-keep class org.tensorflow.lite.** { *; }

# 未开启 -PeraLitert=true 时这些类不存在，避免 R8 告警
-dontwarn org.tensorflow.lite.**

