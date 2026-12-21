package ru.ozero.app.ui.components

enum class TrafficTimeframe(val seconds: Int, val buckets: Int, val labelKey: String) {
    M1(60, 60, "chart_tf_1min"),
    M5(300, 30, "chart_tf_5min"),
    M30(1_800, 30, "chart_tf_30min"),
    H1(3_600, 60, "chart_tf_1h"),
}
