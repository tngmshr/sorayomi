package jp.tngm.sorayomi

internal enum class WeatherCat(val image: Int, val label: String) {
    SUNNY(R.drawable.cat_sunny, "晴れ・ごきげんな猫"),
    CLOUDY(R.drawable.cat_cloudy, "くもり・のんびりした猫"),
    RAIN(R.drawable.cat_rain, "雨・しょんぼりした猫"),
    SNOW(R.drawable.cat_snow, "雪・震える猫"),
    STORM(R.drawable.cat_storm, "雷・嵐・こわがる猫"),
    HOT(R.drawable.cat_hot, "暑い日・ぐったりした猫"),
    COLD(R.drawable.cat_cold, "寒い日・まるくなった猫"),
    NIGHT(R.drawable.cat_night, "夜・すやすや眠る猫"),
}

// cat.js と同じ優先順。旧版の保存済み予報に風速が無いときは NaN で判定する。
internal fun catMood(code: Int, high: Double, wind: Double, night: Boolean, warning: Boolean): WeatherCat = when {
    warning || code in 95..99 || wind >= 15 -> WeatherCat.STORM
    code in setOf(71, 73, 75, 77, 85, 86) -> WeatherCat.SNOW
    code in setOf(51, 53, 55, 56, 57, 61, 63, 65, 66, 67, 80, 81, 82) -> WeatherCat.RAIN
    high.isFinite() && high >= 30 -> WeatherCat.HOT
    high.isFinite() && high <= 5 -> WeatherCat.COLD
    night && code in 0..3 -> WeatherCat.NIGHT
    code in 0..2 -> WeatherCat.SUNNY
    else -> WeatherCat.CLOUDY
}
