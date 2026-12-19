@file:Suppress(
    "MagicNumber",
    "CyclomaticComplexMethod",
    "LongMethod",
    "ReturnCount",
)

package com.mistbell.tavern.v3.feature.era.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs

private val bgBitmapCache =
    object : LruCache<String, Bitmap>(28 * 1024 * 1024) {
        override fun sizeOf(
            key: String,
            value: Bitmap,
        ): Int = value.byteCount
    }

@Composable
internal fun EraStageBackground(
    gameDir: String?,
    place: String?,
    seasonCode: Int = 1,
    nocturnal: Boolean = false,
    weather: String? = null,
    modifier: Modifier = Modifier.fillMaxSize(),
) {
    var currentBitmap by remember(gameDir) { mutableStateOf<Bitmap?>(null) }
    var lastLoadedKey by remember(gameDir) { mutableStateOf<String?>(null) }

    LaunchedEffect(gameDir, place, seasonCode, nocturnal, weather) {
        if (gameDir == null) return@LaunchedEffect
        val cleanPlace = place?.trim().orEmpty()
        if (cleanPlace.isEmpty() && currentBitmap != null) return@LaunchedEffect
        val effectiveSeason =
            if (weather?.contains("雪") == true) {
                4
            } else {
                seasonCode.coerceIn(1, 4)
            }
        val nightBit = if (nocturnal) 1 else 0
        val cacheKey = "$gameDir|$cleanPlace|$effectiveSeason|$nightBit"
        if (cacheKey == lastLoadedKey && currentBitmap != null && !currentBitmap!!.isRecycled) {
            return@LaunchedEffect
        }
        val cached = bgBitmapCache.get(cacheKey)
        if (cached != null && !cached.isRecycled) {
            lastLoadedKey = cacheKey
            currentBitmap = cached
            return@LaunchedEffect
        }
        val loaded =
            withContext(Dispatchers.IO) {
                runCatching {
                    EraStageBackgroundBgi.loadByBgi(
                        gameDir = gameDir,
                        rawPlace = cleanPlace,
                        season = effectiveSeason,
                        night = nightBit,
                    )?.let { return@runCatching it }

                    val placeId = EraPlaceTable.idOf(gameDir, cleanPlace)
                    val disk = findDiskBackground(gameDir, cleanPlace, placeId, nocturnal)
                    if (disk != null) return@runCatching decode(disk)
                    if (!EraResourcePak.hasPak(gameDir)) return@runCatching null
                    val pakFile = findPakBackground(gameDir, cleanPlace, placeId, nocturnal)
                    pakFile?.let { decode(it) }
                }.getOrNull()
            }
        if (loaded != null && !loaded.isRecycled) {
            bgBitmapCache.put(cacheKey, loaded)
            lastLoadedKey = cacheKey
            currentBitmap = loaded
        }
    }

    val bmp = currentBitmap
    if (bmp != null && !bmp.isRecycled) {
        Image(
            bitmap = bmp.asImageBitmap(),
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = modifier,
        )
    }
}

internal object EraStageBackgroundBgi {
    private val gameBgiCache = ConcurrentHashMap<String, Map<String, String>>()

    private val PLACE_SYNONYMS =
        mapOf(
            "樱花道的鸟居" to "神社鸟居",
            "鸟居" to "神社鸟居",
            "博丽神社鸟居" to "神社鸟居",
            "博丽神社" to "神社境内",
            "境内" to "神社境内",
            "本堂" to "神社本堂",
            "走廊" to "神社走廊",
            "缘侧" to "神社走廊",
            "神社檐廊" to "神社走廊",
            "赛钱箱" to "神社赛銭箱",
            "神社赛钱箱" to "神社赛銭箱",
            "净手池" to "神社净手池",
            "手水舍" to "神社净手池",
            "庭院" to "神社庭院",
            "玄关" to "神社玄关",
            "客厅" to "大别墅客厅",
            "厨房" to "神社厨房",
            "浴室" to "通用浴室",
            "红魔馆浴室" to "红魔馆浴场",
            "红魔馆大浴场" to "红魔馆浴场",
            "大浴场" to "红魔馆浴场",
            "钱汤" to "大众浴场",
            "人里浴场" to "大众浴场",
            "人间之里浴场" to "大众浴场",
            "守矢神社浴室" to "守矢神社卫浴",
            "梦幻遗迹浴室" to "梦幻遗迹卫浴",
            "万魔殿浴室" to "万魔殿大浴室",
            "旧地狱温泉" to "旧都温泉",
            "地底温泉" to "旧都温泉",
            "间歇泉" to "间歇泉地下中枢",
            "大别墅" to "大别墅庭",
            "妖精的大树" to "三月精大厅",
            "三月精的家" to "三月精大厅",
            "守矢神社分社" to "守矢分社",
            "人间之里" to "人里广场",
            "中央广场" to "人里广场",
            "雾之湖" to "雾之湖湖畔",
            "湖畔" to "雾之湖湖畔",
            "红魔馆" to "红魔馆大厅",
            "正门" to "红魔馆正门",
            "迷途竹林" to "竹林",
            "竹林入口" to "竹林",
            "永远亭" to "永远亭外",
            "永远亭内" to "永远亭客厅",
            "梦幻馆" to "梦幻馆外",
            "魔法之森" to "魔法之森入口",
            "森林入口" to "魔法之森入口",
            "白玉楼" to "白玉楼庭",
            "八云邸" to "八云邸庭",
            "命莲寺" to "命莲寺山门",
            "命莲寺境内" to "命莲寺山门",
            "神灵庙" to "神灵庙大门",
            "妖怪之山山麓" to "树海道入口",
            "妖怪之山山顶" to "山顶入口",
            "守矢神社" to "守矢神社境内",
            "有顶天" to "有顶天街",
            "天界" to "有顶天街",
            "地灵殿" to "地灵殿大厅",
            "旧地狱" to "旧都大街",
            "旧地狱街道" to "旧都大街",
            "绵月亭" to "绵月亭正门",
            "万魔殿" to "万魔殿大厅",
            "雾之湖～红魔馆" to "红魔馆正门",
            "三途之川～冥界" to "三途之川",
            "妖怪之山·麓" to "树海道入口",
            "妖怪之山·顶" to "山顶入口",
            "地底" to "地灵殿前",
            "梦的世界～月" to "槐安通路",
            "魔界" to "传送门",
        )

    private val BUILTIN_BGI: Map<String, String> by lazy {
        val out = HashMap<String, String>(1024)

        fun reg(
            place: String,
            prefix: String,
            seasonal: Boolean,
            hasNight: Boolean,
        ) {
            if (seasonal) {
                for (s in 1..4) {
                    out["${place}_${s}_0"] = "$prefix/${s}_0.webp".replace("//", "/")
                    if (hasNight) out["${place}_${s}_1"] = "$prefix/${s}_1.webp".replace("//", "/")
                }
            } else {
                out["${place}_0_0"] = "${prefix}_0_0.webp"
                if (hasNight) out["${place}_0_1"] = "${prefix}_0_1.webp"
            }
        }

        out["通用浴室_0_0"] = "通用/通用浴室_昼.webp"
        out["通用浴室_0_1"] = "通用/通用浴室_夜.webp"
        out["山中小屋_0_0"] = "通用/山中小屋_昼.webp"
        out["山中小屋_0_1"] = "通用/山中小屋_夜.webp"
        out["隙间_0_0"] = "通用/隙间_昼.webp"
        out["隙间_0_1"] = "通用/隙间_夜.webp"

        listOf(
            "神社鸟居" to 1, "神社净手池" to 2, "神社走廊" to 3, "神社庭院" to 4,
            "守矢分社" to 6, "镇守之森" to 7, "梦幻遗迹" to 8, "大别墅温泉" to 9,
            "大别墅庭" to 10, "参道" to 21, "神社温泉" to 23, "神社境内" to 49,
        ).forEach { (p, idx) -> reg(p, "00/$idx", seasonal = true, hasNight = true) }
        listOf(
            "后宫别墅" to 5, "神社赛銭箱" to 11, "神社本堂" to 12, "神社库房" to 13,
            "神社玄关" to 14, "神社厨房" to 15, "神社起居室" to 16, "神社更衣室" to 17,
            "神社浴室" to 18, "灵梦私室" to 19, "神社仓库" to 20, "温泉更衣室" to 22,
            "三月精厨房" to 24, "三月精浴室" to 25, "三月精私室" to 26, "神社别馆" to 27,
            "神社和室" to 28, "大别墅主卧" to 29, "大别墅厨房" to 30, "大别墅客厅" to 31,
            "大别墅客卧" to 32, "大别墅宴会厅" to 33, "先代小屋" to 34,
        ).forEach { (p, idx) -> reg(p, "00/$idx", seasonal = false, hasNight = true) }
        listOf(
            "神社厕所" to 35, "三月精大厅" to 36, "三月精二阶走廊" to 37, "三月精地下室" to 38,
            "梦幻遗迹大厅" to 39, "梦幻遗迹卫浴" to 40, "梦幻遗迹食堂" to 41, "梦幻遗迹厨房" to 42,
            "梦幻遗迹主卧" to 43, "梦幻遗迹二楼走廊" to 44, "梦幻遗迹舰桥" to 45, "梦幻遗迹资料室" to 46,
            "梦幻遗迹研究室" to 47, "梦幻遗迹仓库" to 48,
        ).forEach { (p, idx) -> reg(p, "00/$idx", seasonal = false, hasNight = false) }

        listOf(
            "地藏小路" to 1,
            "命莲寺后院" to 2,
            "命莲寺后院外景走廊" to 3,
            "命莲寺山门" to 4,
            "命莲寺墓地" to 5,
        ).forEach { (p, idx) -> reg(p, "01/$idx", seasonal = true, hasNight = true) }
        listOf(
            "命莲寺后院内部走廊" to 6, "命莲寺后院玄关" to 7, "命莲寺后院客厅" to 8,
            "命莲寺通用卧室" to 9, "命莲寺本堂" to 10, "命莲寺讲堂" to 11,
            "神灵庙大门" to 13, "神灵庙钟楼" to 14, "神灵庙邪仙楼" to 15, "神灵庙道场" to 16,
            "神灵庙调药室" to 17, "神灵庙枯山水" to 18, "神灵庙客厅" to 19, "神灵庙通用私室" to 20, "神灵庙走廊" to 21,
        ).forEach { (p, idx) -> reg(p, "01/$idx", seasonal = false, hasNight = true) }
        reg("命莲寺经藏", "01/12", seasonal = false, hasNight = false)

        listOf(
            "人里广场" to 1,
            "人里的门" to 12,
            "南大街" to 13,
            "东大街" to 14,
            "北大街" to 15,
            "西大街" to 16,
            "瞭望塔" to 17,
            "长屋前" to 18,
        ).forEach { (p, idx) -> reg(p, "02/$idx", seasonal = true, hasNight = true) }
        listOf(
            "铃奈庵" to 2, "鲵吞亭" to 3, "寺子屋" to 4, "警察署" to 5, "私人房间" to 7,
            "稗田邸" to 8, "甜品店" to 9, "商家町" to 10, "食料品店" to 11, "酒屋" to 19,
            "咖啡店" to 20, "花店" to 21, "料理屋" to 22, "集会所" to 23, "蔬菜店" to 24, "公共水井" to 25,
        ).forEach { (p, idx) -> reg(p, "02/$idx", seasonal = false, hasNight = true) }
        listOf("大众浴场" to 6, "情侣酒店" to 26, "公共厕所" to 27).forEach { (p, idx) ->
            reg(p, "02/$idx", seasonal = false, hasNight = false)
        }

        listOf("红魔馆正门" to 1, "红魔馆后院" to 11, "雾之湖湖畔" to 12, "红魔馆露台" to 13).forEach { (p, idx) ->
            reg(p, "03/$idx", seasonal = true, hasNight = true)
        }
        listOf(
            "红魔馆大厅" to 2, "红魔馆餐厅" to 3, "红魔馆会客室" to 4, "大图书馆" to 5, "守卫小屋" to 6,
            "帕秋莉私室" to 8, "大妖精的家" to 14, "冰屋" to 15, "废洋馆大厅" to 17, "废洋馆卧室" to 18,
            "二楼走廊" to 22, "咲夜私室" to 23, "红魔馆空房间" to 24, "蕾米私室" to 25, "红魔馆值班室" to 26, "红魔馆厨房" to 28,
        ).forEach { (p, idx) -> reg(p, "03/$idx", seasonal = false, hasNight = true) }
        listOf(
            "红魔馆仓库" to 7,
            "小恶魔私室" to 9,
            "地下走廊" to 10,
            "雾之湖湖底" to 16,
            "红魔馆浴场" to 19,
            "佣人间" to 20,
            "芙兰私室" to 21,
            "红魔馆厕所" to 27,
        ).forEach { (p, idx) -> reg(p, "03/$idx", seasonal = false, hasNight = false) }

        listOf(
            "竹林" to 1, "永远亭外" to 2, "太阳花田" to 3, "竹林居所" to 8, "花田居所" to 9,
            "梦幻馆外" to 10, "夜雀小摊" to 15, "竹林温泉" to 16, "永远亭外景走廊" to 17,
            "永远亭后院" to 18, "梦幻馆阳台" to 19, "梦幻馆露台" to 20,
        ).forEach { (p, idx) -> reg(p, "04/$idx", seasonal = true, hasNight = true) }
        listOf(
            "永远亭走廊" to 5, "永远亭起居室" to 6, "永远亭卧室" to 7, "梦幻馆卧室" to 11,
            "梦幻馆客厅" to 12, "梦幻馆大厅" to 13, "梦幻馆餐厅" to 14, "永远亭候诊室" to 21,
            "永远亭配药室" to 22, "永远亭客厅" to 24, "永远亭厨房" to 25, "永远亭浴室" to 26,
            "梦幻馆玄关" to 27, "梦幻馆浴室" to 28, "梦幻馆走廊" to 29, "永远亭诊疗室" to 30,
        ).forEach { (p, idx) -> reg(p, "04/$idx", seasonal = false, hasNight = true) }
        listOf("永远亭厕所" to 23, "永远亭仓库" to 31, "梦幻馆厕所" to 32, "梦幻馆仓库" to 33).forEach { (p, idx) ->
            reg(p, "04/$idx", seasonal = false, hasNight = false)
        }

        listOf(
            "魔法之森入口" to 1,
            "魔法之森岔道" to 2,
            "魔法广场" to 3,
            "古木的大树" to 4,
            "菌菇丛生地" to 5,
            "再思之道" to 6,
            "人偶洋馆前" to 7,
            "人偶洋馆阳台" to 8,
        ).forEach { (p, idx) -> reg(p, "05/$idx", seasonal = true, hasNight = true) }
        listOf(
            "人偶洋馆客厅" to 9, "人偶洋馆卧室" to 10, "人偶洋馆研究室" to 11, "人偶洋馆二楼" to 12,
            "人偶洋馆浴室" to 13, "人偶洋馆仓库" to 14, "魔理沙宅客厅" to 16, "魔理沙宅寝室" to 17,
            "魔理沙宅研究室" to 18, "艾伦魔法店" to 21, "露米娅的栖息处" to 27, "无缘塚" to 28,
            "香霖堂" to 29, "莉格露的栖息处" to 30, "朱鹭子的栖息处" to 31,
        ).forEach { (p, idx) -> reg(p, "05/$idx", seasonal = false, hasNight = true) }
        listOf(
            "雾雨魔法店" to 15,
            "魔理沙宅仓库" to 19,
            "魔理沙宅浴室" to 20,
            "艾伦宅仓库" to 22,
            "艾伦宅寝室" to 23,
            "艾伦宅浴室" to 24,
            "成美的小屋" to 25,
            "慧之子的栖息处" to 26,
        ).forEach { (p, idx) -> reg(p, "05/$idx", seasonal = false, hasNight = false) }

        listOf(
            "三途之川" to 2, "彼岸" to 3, "润美的家" to 5, "璎花的家" to 6, "是非曲直厅通用私室" to 11,
            "是非曲直厅浴室" to 12, "冥界之门" to 13, "白玉楼庭" to 14, "白玉楼走廊" to 15, "幽幽子私室" to 16,
            "白玉楼通用私室" to 17, "白玉楼厨房" to 18, "白玉楼浴室" to 19, "白玉楼客厅" to 20, "西行妖" to 21,
            "八云邸玄关" to 22, "八云邸庭" to 24, "紫私室" to 25, "八云邸通用私室" to 26, "八云邸厨房" to 28, "八云邸客厅" to 29,
        ).forEach { (p, idx) -> reg(p, "06/$idx", seasonal = false, hasNight = true) }
        listOf(
            "中有之道" to 1, "地狱" to 4, "是非曲直厅大堂" to 7, "法庭" to 8, "是非曲直厅走廊" to 9,
            "是非曲直厅等候室" to 10, "八云邸走廊" to 23, "八云邸浴室" to 27, "异界的关卡" to 30,
            "畜生界大都市" to 31, "畜生界通用浴室" to 32, "畜生界通用客厅" to 33, "畜生界通用寝室" to 34,
            "灵长园" to 35, "灵长园浴室" to 36, "灵长园通用私室" to 37,
        ).forEach { (p, idx) -> reg(p, "06/$idx", seasonal = false, hasNight = false) }

        listOf(
            "树海道入口" to 1,
            "妖怪之山山道" to 2,
            "玄武之泽" to 3,
            "猫之里" to 4,
            "大蛤蟆之池" to 5,
            "秘天崖" to 6,
            "秋姐妹田" to 7,
            "圣域入口" to 8,
        ).forEach { (p, idx) -> reg(p, "07/$idx", seasonal = true, hasNight = true) }
        listOf(
            "秋姐妹的家玄关" to 9, "秋姐妹的私室" to 10, "招财猫的家" to 11, "山童宣传站" to 12,
            "仙人宅邸玄关" to 14, "仙人宅邸厨房" to 15, "仙人宅邸道场" to 16, "仙人宅邸庭" to 17,
            "仙人宅邸浴室" to 18, "仙人宅邸二楼客厅" to 19, "仙人宅邸书房" to 20, "仙人宅邸大鹫屋" to 21,
            "仙人宅邸起居室" to 22, "仙人宅邸主卧" to 23, "仙人宅邸客房" to 24, "间歇泉地下中枢" to 25,
            "山中密道" to 26, "圣域深道" to 27, "猿猴通路" to 28, "月都秘道" to 29,
        ).forEach { (p, idx) -> reg(p, "07/$idx", seasonal = false, hasNight = true) }
        listOf(
            "河童宣传站" to 30, "浅间净秽山" to 31, "四季竖穴" to 32, "净秽山私室" to 33, "净秽山浴室" to 34,
            "化石丛林" to 35, "月海通路" to 36, "化石深道" to 37, "磐永神社本殿" to 38, "磐永神社内屋" to 39,
        ).forEach { (p, idx) -> reg(p, "07/$idx", seasonal = false, hasNight = false) }

        listOf(
            "山顶入口" to 1, "山顶桥上" to 2, "索道站" to 3, "顶上" to 4, "守矢参道" to 5,
            "守矢神社境内" to 6, "山之湖" to 7, "守矢神社庭院" to 8, "守矢神社走廊" to 9, "桃林" to 10,
            "龙宅前院" to 11, "龙宅露台" to 12, "虹龙洞" to 13, "龙宅后院" to 14,
        ).forEach { (p, idx) -> reg(p, "08/$idx", seasonal = true, hasNight = true) }
        listOf(
            "瀑布背面" to 15, "守矢神社本殿" to 16, "守矢社务所" to 17, "守矢神社卧室" to 18,
            "守矢神社厨房" to 19, "守矢神社卫浴" to 20, "玄云海" to 21, "比那名居邸前" to 22,
            "有顶天街" to 23, "比那名居邸会客厅" to 24, "比那名居邸厨房" to 25, "比那名居邸浴室" to 26,
            "比那名居邸客厅" to 27, "比那名居邸和室" to 28, "天子私室" to 29, "衣玖私室" to 30,
            "龙宅走廊" to 31, "龙宅客卧" to 32, "龙宅主卧" to 33, "龙宅客厅" to 34, "龙宅餐厅" to 35,
            "龙宅厨房" to 36, "龙宅工作间" to 37,
        ).forEach { (p, idx) -> reg(p, "08/$idx", seasonal = false, hasNight = true) }
        listOf(
            "龙宅浴室" to 38,
            "百百世的家" to 39,
            "比那名居邸库房" to 40,
            "比那名居邸玄关" to 41,
            "守矢神社客厅" to 42,
            "守矢神社内走廊" to 43,
        ).forEach { (p, idx) -> reg(p, "08/$idx", seasonal = false, hasNight = false) }

        listOf(
            "地灵殿前" to 1, "地灵殿客厅" to 2, "地灵殿一楼走廊" to 3, "地灵殿厕所" to 4, "地灵殿厨房" to 5,
            "地灵殿仓库" to 6, "地灵殿通用卧室" to 7, "地灵殿餐厅" to 8, "地灵殿二楼走廊" to 9, "地灵殿露台" to 10,
            "恋私室" to 11, "觉私室" to 12, "地灵殿书房" to 13, "地灵殿浴室" to 14, "地灵殿后院" to 15,
            "地灵殿蔷薇园" to 16, "地灵殿中庭" to 17, "灼热地狱" to 18, "人工太阳" to 19, "血池地狱" to 20,
            "旧都大街" to 21, "旧都后街" to 22, "旧都酒楼" to 23, "旧都温泉" to 24, "旧都内部小屋" to 25,
            "鬼的聚集场所" to 26, "旧都小胡同" to 27, "旧都外围小屋" to 28, "旧都外围街道" to 29,
            "旧地狱河畔" to 30, "旧地狱桥" to 31, "幻想风穴" to 32,
        ).forEach { (p, idx) -> reg(p, "09/$idx", seasonal = false, hasNight = false) }

        listOf(
            "槐安通路" to 1, "月之都" to 2, "玉兔街" to 3, "玉兔街广场" to 4, "月都宅邸" to 5, "月都卧室" to 6,
            "玉兔街私室" to 7, "玉兔街餐馆" to 8, "玉兔街甜品店" to 9, "玉兔街酒屋" to 10, "玉兔街蔬果店" to 11,
            "月都桃林" to 12, "月都静海沙滩" to 13, "月之静海" to 14, "绵月亭正门" to 15, "绵月亭玄关" to 16,
            "绵月亭一层回廊" to 17, "绵月亭值班室" to 18, "绵月亭玉兔食堂" to 19, "绵月亭餐厅" to 20,
            "绵月亭厨房" to 21, "绵月亭食料库" to 22, "绵月亭浴室" to 23, "绵月亭宝物库" to 24, "绵月亭客房" to 25,
            "绵月亭中庭" to 26, "绵月亭凉亭" to 27, "绵月亭二层回廊" to 28, "绵月亭丰姬私室" to 29,
            "绵月亭依姫私室" to 30, "绵月亭书房" to 31, "绵月亭会客厅" to 32, "哆来咪宅起居室" to 33,
            "哆来咪宅卧室" to 34, "哆来咪宅仓库" to 35, "哆来咪宅盥洗室" to 36, "哆来咪宅浴室" to 37,
            "纯狐邸玄关" to 38, "纯狐邸起居室" to 39, "纯狐邸厨房" to 40, "纯狐邸卧室" to 41, "纯狐邸仓库" to 42,
            "纯狐邸浴室" to 43, "纯狐邸中庭" to 44, "纯狐邸屋顶" to 45,
        ).forEach { (p, idx) -> reg(p, "10/$idx", seasonal = false, hasNight = false) }

        listOf(
            "传送门" to 1, "萨拉小屋" to 2, "萨拉小屋浴室" to 3, "万魔殿仿" to 4, "黄昏街" to 5, "商贸城" to 6,
            "别墅区" to 7, "星辰之家外" to 8, "别墅区宅邸" to 9, "星辰之家走廊" to 10, "星辰之家公寓" to 11,
            "星辰之家浴室" to 12, "先知环形路" to 13, "智者写字楼外" to 14, "智者写字楼走廊" to 15,
            "朝仓研究室实验区" to 16, "朝仓研究室数据处理区" to 17, "朝仓私室" to 18, "朝仓浴室" to 19,
            "流光巷" to 20, "渡鸦小区外" to 21, "渡鸦小区走廊" to 22, "明罗道场" to 23, "魔眼仪式间" to 24,
            "矜羯罗练功房" to 25, "渡鸦小区厨房" to 26, "渡鸦小区卧室" to 27, "渡鸦小区浴室" to 28,
            "万魔殿庭院" to 29, "万魔殿大厅" to 30, "万魔殿一层左走廊" to 31, "万魔殿厨房" to 32,
            "万魔殿餐厅" to 33, "万魔殿一层右走廊" to 34, "万魔殿菜园" to 35, "万魔殿中控室" to 36,
            "万魔殿会客厅" to 37, "万魔殿二层左走廊" to 38, "万魔殿二层右走廊" to 39, "万魔殿宴会厅" to 40,
            "万魔殿客卧" to 41, "万魔殿大浴室" to 42, "万魔殿主卧" to 43, "堕落神殿" to 44, "堕落神殿主教堂" to 45,
            "堕落神殿会客室" to 46, "堕落神殿厨房" to 47, "堕落神殿走廊" to 48, "堕落神殿厕所" to 49,
            "堕落神殿浴室" to 50, "依莉斯卧室" to 51, "萨丽艾尔卧室" to 52, "冰雪世界冰原" to 53,
            "冰雪世界冰湖" to 54, "法界" to 55,
        ).forEach { (p, idx) -> reg(p, "11/$idx", seasonal = false, hasNight = false) }

        out
    }

    private val KNOWN_PLACES: Set<String> by lazy {
        (BUILTIN_BGI.keys.map { it.substringBefore('_') } + PLACE_SYNONYMS.keys).toSet()
    }

    fun isKnownPlace(name: String): Boolean = name in KNOWN_PLACES

    fun matchPlaceInStatusLine(line: String): String? =
        KNOWN_PLACES
            .filter { it.length >= 2 && line.contains(it) }
            .maxByOrNull { it.length }

    private fun tableOf(gameDir: String): Map<String, String> =
        gameBgiCache.getOrPut(gameDir) {
            val merged = HashMap<String, String>(BUILTIN_BGI)
            val diskCandidates =
                listOf(
                    File(gameDir, "resources/BGI.csv"),
                    File(gameDir, "resources/背景图/BGI.csv"),
                    File(gameDir, "BGI.csv"),
                )
            val diskText = diskCandidates.firstOrNull { it.isFile }?.let { runCatching { it.readText() }.getOrNull() }
            val pakText =
                if (diskText == null && EraResourcePak.hasPak(gameDir)) {
                    EraResourcePak.findEntry(gameDir, "BGI.csv")
                        ?.let { EraResourcePak.materializeText(gameDir, it) }
                } else {
                    null
                }
            val rawCsv = diskText ?: pakText
            if (!rawCsv.isNullOrBlank()) {
                rawCsv.lineSequence().forEach { rawLine ->
                    val line = rawLine.trim().removePrefix("\uFEFF").substringBefore(';').trim()
                    if (line.isEmpty()) return@forEach
                    val cols = line.split(',')
                    if (cols.size >= 2) {
                        val k = cols[0].trim()
                        val v = cols[1].trim().replace('\\', '/')
                        if (k.isNotEmpty() && v.isNotEmpty()) merged[k] = v
                    }
                }
            }
            merged
        }

    private fun normalizeBgiQuery(raw: String): String =
        EraPlaceTable.foldPlaceText(raw)
            .replace(Regex("""\s*\d+\s*分$"""), "")
            .replace("三妖精之家", "三月精")
            .replace("三妖精", "三月精")
            .replace("更衣间", "更衣室")
            .replace("脱衣所", "更衣室")
            .replace("的内院", "后院")
            .replace("広间", "大厅")
            .replace("広間", "大厅")
            .replace("居间", "起居室")
            .replace("居間", "起居室")
            .replace("台所", "厨房")
            .replace("廁", "厕所")
            .replace("辉夜私室", "永远亭卧室")
            .replace("·", "")
            .replace("・", "")
            .trim()

    private fun resolveCanonicalPlace(
        table: Map<String, String>,
        rawPlace: String,
    ): String? {
        if (rawPlace.isBlank()) return null
        val clean = rawPlace.replace(Regex("""\s*\d+\s*分$"""), "").trim()
        val norm = normalizeBgiQuery(clean)
        val allPlaces = table.keys.map { it.substringBefore('_') }.toSet()
        if (clean in allPlaces) return clean
        if (norm in allPlaces) return norm
        PLACE_SYNONYMS[clean]?.let { return it }
        PLACE_SYNONYMS[norm]?.let { return it }
        allPlaces.firstOrNull { it.endsWith(norm) || norm.endsWith(it) }?.let { return it }
        allPlaces.filter { it.contains(norm) || norm.contains(it) }
            .maxByOrNull { it.length }
            ?.let { return it }
        return null
    }

    fun loadByBgi(
        gameDir: String,
        rawPlace: String,
        season: Int,
        night: Int,
    ): Bitmap? {
        val table = tableOf(gameDir)
        val bgiPlace = resolveCanonicalPlace(table, rawPlace) ?: return null
        val candidateKeys =
            listOf(
                "${bgiPlace}_${season}_$night",
                "${bgiPlace}_0_$night",
                "${bgiPlace}_${season}_0",
                "${bgiPlace}_0_0",
                "${bgiPlace}_1_$night",
                "${bgiPlace}_1_0",
            )
        val relPath =
            candidateKeys.firstNotNullOfOrNull { table[it] }
                ?: table.entries.firstOrNull { it.key.startsWith("${bgiPlace}_") }?.value
                ?: return null

        val searchPaths =
            listOf(
                "resources/背景图/$relPath",
                "resources/BGI/$relPath",
                "resources/$relPath",
                "背景图/$relPath",
                "BGI/$relPath",
                relPath,
            )
        return EraResourcePak.loadBitmap(gameDir, searchPaths, 1920)
    }
}

private val REGION_KEYWORDS =
    listOf(
        "神社", "鸟居", "境内", "本堂", "走廊", "竹林", "永远", "红魔", "湖",
        "人间", "人里", "命莲寺", "寺", "森", "山", "守矢", "地底", "地灵", "冥界", "白玉楼", "月", "梦",
    )

private fun findDiskBackground(
    gameDir: String,
    place: String,
    placeId: Int?,
    nocturnal: Boolean,
): File? {
    val roots =
        listOf("backgrounds", "bg", "背景", "resources/背景图", "resources/backgrounds")
            .map { File(gameDir, it) }
            .filter { it.isDirectory }
    for (root in roots) {
        val files =
            root.walkTopDown().filter {
                it.isFile && it.extension.lowercase() in setOf("png", "jpg", "jpeg", "webp")
            }.take(500).sortedBy { it.name }.toList()
        if (files.isEmpty()) continue
        if (placeId != null) {
            files.firstOrNull {
                val stem = it.nameWithoutExtension
                stem == "$placeId" || stem.startsWith("${placeId}_")
            }?.let { return it }
        }
        if (place.isNotEmpty()) {
            val matches =
                files.filter {
                    it.nameWithoutExtension.contains(place) || place.contains(it.nameWithoutExtension)
                }
            if (matches.isNotEmpty()) {
                if (nocturnal) {
                    matches.firstOrNull { it.nameWithoutExtension.endsWith("_1") || it.nameWithoutExtension.contains("夜") }
                        ?.let { return it }
                }
                return matches.first()
            }
            val matchedKw = REGION_KEYWORDS.firstOrNull { place.contains(it) }
            if (matchedKw != null) {
                val kwFiles = files.filter { it.nameWithoutExtension.contains(matchedKw) }
                if (kwFiles.isNotEmpty()) {
                    return kwFiles[abs(place.hashCode()) % kwFiles.size]
                }
            }
            return files[abs(place.hashCode()) % files.size]
        }
        return files.first()
    }
    return null
}

private fun findPakBackground(
    gameDir: String,
    place: String,
    placeId: Int?,
    nocturnal: Boolean,
): File? {
    val nightSuffix = if (nocturnal) "_1." else "_0."
    if (placeId != null) {
        val byId =
            EraResourcePak.materializeFirst(gameDir) { name ->
                val base = name.substringAfterLast('/')
                name.contains("/背景图/") &&
                    (base.startsWith("${placeId}_") || base.startsWith("$placeId."))
            }
        if (byId != null) return byId
    }
    if (place.isNotEmpty()) {
        val byExact =
            EraResourcePak.materializeFirst(gameDir) { name ->
                name.contains("/背景图/") && name.contains(place) && name.contains(nightSuffix)
            }
                ?: EraResourcePak.materializeFirst(gameDir) { name ->
                    name.contains("/背景图/") && name.contains(place)
                }
        if (byExact != null) return byExact

        val matchedKw = REGION_KEYWORDS.firstOrNull { place.contains(it) }
        if (matchedKw != null) {
            val byKw =
                EraResourcePak.materializeFirst(gameDir) { name ->
                    name.contains("/背景图/") && name.contains(matchedKw)
                }
            if (byKw != null) return byKw
        }

        val bgEntries =
            EraResourcePak.imageEntries(gameDir)
                .filter { it.contains("/背景图/") && (it.contains(nightSuffix) || !nocturnal) }
                .ifEmpty { EraResourcePak.imageEntries(gameDir).filter { it.contains("/背景图/") } }
                .sorted()
        if (bgEntries.isNotEmpty()) {
            val picked = bgEntries[abs(place.hashCode()) % bgEntries.size]
            return EraResourcePak.materializeFirst(gameDir) { it == picked }
        }
    }
    return EraResourcePak.materializeFirst(gameDir) { name -> name.contains("/背景图/") }
}

private fun decode(file: File): Bitmap? {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(file.absolutePath, bounds)
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
    var sample = 1
    while (bounds.outWidth / sample > 1920 || bounds.outHeight / sample > 1920) sample *= 2
    return runCatching {
        BitmapFactory.decodeFile(
            file.absolutePath,
            BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.RGB_565
            },
        )
    }.getOrNull()
}
