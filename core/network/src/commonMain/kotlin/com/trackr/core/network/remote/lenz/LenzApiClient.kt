package com.trackr.core.network.remote.lenz

import com.trackr.core.domain.math.RouteProjectionMath
import com.trackr.core.model.BusLineDetail
import com.trackr.core.model.BusLineDirection
import com.trackr.core.model.BusLineSummary
import com.trackr.core.model.BusStop
import com.trackr.core.model.DataSourceType
import com.trackr.core.model.LineOperatingState
import com.trackr.core.model.LiveBus
import com.trackr.core.model.ProvinceCityCatalog
import com.trackr.core.model.TransitCity
import com.trackr.core.network.json.JSONArray
import com.trackr.core.network.json.JSONObject
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlin.time.Clock

/**
 * 朗斯通信「掌上出行」数据源 API 客户端
 * 涵盖：
 * 1. 城市列表远程拉取与本地容灾缓存（XML 解析）
 * 2. 线路搜索（TCP CMD 83）
 * 3. 线路详情与站点列表（TCP CMD 81）
 * 4. 实时在途车辆位置与状态（TCP CMD 84）
 */
class LenzApiClient {
    companion object {
        internal fun cityOf(name: String, ip: String, port: Int, areaCode: String, province: String, region: String) = TransitCity(
            cityId = "lz:$name",
            cityName = name,
            province = province,
            parentCity = region.takeIf { it != name && region != "其他" },
            mygolbsCityCode = areaCode.takeIf { it.isNotBlank() },
            lenzServerIp = ip,
            lenzServerPort = port
        )

        internal data class RouteTag(val number: String, val note: String? = null)

        /**
         * 城市内的线路号（「几路车」）。
         *
         * 朗斯协议只回线路名（如「范县至王楼镇」），不带 1路/2路 这种编号。
         * 这里按范县城乡公交公众号公布的冬季时间表，**逐条**把 25 条线路对上 1-12 路：
         * - 常见一个线路号对应多台车跑同一条线，所以不会重复使用；
         * - 时间表里没有的线路（旅游专线、城际线、支线）一律不编号，避免张冠李戴；
         * - 同一线路号确实有两套跑法时（8 路东行/南行、11 路两条走向），
         *   用括号把区别标出来。
         */
        private val ROUTE_NUMBERS: Map<String, Map<String, RouteTag>> = mapOf(
            "范县" to mapOf(
                "范县至王楼镇" to RouteTag("1路"),
                "范县至濮城镇" to RouteTag("2路"),
                "范县至彭楼水库" to RouteTag("3路"),
                "范县至辛庄" to RouteTag("4路"),
                "范县至杨集乡" to RouteTag("5路"),
                "范县至陈庄" to RouteTag("6路"),
                "范县至龙王庄镇" to RouteTag("7路"),
                "范县至陆集乡（线路1东行）" to RouteTag("8路"),
                "范县至陆集乡（线路2南行）" to RouteTag("8路"),
                "范县至张庄乡" to RouteTag("9路"),
                "范县至颜村铺乡" to RouteTag("10路"),
                "范县至陈庄（石大庙）" to RouteTag("12路"),
                "范县至高码头镇" to RouteTag("11路", "线路1"),
                "范县-仲庄-高码头" to RouteTag("11路", "线路2")
            )
        )

        /** 这条线路是几路车；时间表里没有对应就返回 null */
        internal fun routeNumberFor(cityName: String?, routeName: String): String? =
            cityName?.let { ROUTE_NUMBERS[it]?.get(routeName) }?.number

        /** 展示名：「1路 范县至王楼镇」，有需要说明的再补「（…）」；没有对应就保持原名 */
        internal fun displayRouteName(cityName: String?, routeName: String): String {
            val tag = cityName?.let { ROUTE_NUMBERS[it]?.get(routeName) } ?: return routeName
            val base = if (routeName.startsWith(tag.number)) routeName else "${tag.number} $routeName"
            return if (tag.note.isNullOrBlank()) base else "$base（${tag.note}）"
        }

        private fun isKnownServer(ip: String, port: Int): Boolean =
            BUNDLED_LENZ_CITIES.any { it.lenzServerIp == ip && it.lenzServerPort == port }

        /**
         * 线路的运营信息缓存（线路 id -> 首班/末班/下一班）。
         *
         * 朗斯没有「发车时刻表」接口：和原版掌上出行 App 一样，只有
         * - 检索线路时随线路返回的首班 `fdtime` / 末班 `ldtime`；
         * - 查车辆位置时返回的 `ndTime`（下一班计划发车时间）。
         * 这里按线路 id 存下来，详情页和时刻表弹窗直接用。
         */
        internal data class LineMeta(
            val firstTime: String = "",
            val lastTime: String = "",
            val nextDeparture: String = ""
        )

        /** 组帧：载荷一律按 GBK 编码（服务器只认 GBK，UTF-8 的中文关键词会被丢弃） */
        fun packFrame(cmd: Int, payload: String): ByteArray {
            val payloadBytes = lenzEncodeGbk(payload)
            // s3 的低 10 位是载荷长度（见 [LenzFrames]），单帧最多 1023 字节
            val len = payloadBytes.size
            require(len <= 0x3FF) { "Lenz 请求载荷过长：$len 字节" }
            val header = byteArrayOf(0x02, ((len shr 8) and 0x03).toByte(), (len and 0xFF).toByte(), cmd.toByte(), 0x00, 0x01)
            val tail = byteArrayOf(0x00, 0xFE.toByte(), 0x03)
            return header + payloadBytes + tail
        }

        /**
         * 检索类型（和原 App 一致）：
         * - 纯数字 / 字母+数字（线路号）→ 0
         * - 纯中文且不含「线」→ 1（会连途经站一起匹配，结果更多）
         * - 其余 → 0
         */
        internal fun searchTypeOf(keyword: String): Int {
            val k = keyword.trim()
            if (k.isEmpty()) return 0
            if (k.all { it.isDigit() }) return 0
            if (k[0].isLetter() && k[0].code < 128 && k.drop(1).all { it.isDigit() }) return 0
            val allChinese = k.all { it in '一'..'龥' }
            return if (allChinese && !k.contains("线")) 1 else 0
        }

        /** 把任意文本安全地放进 JSON 字符串字面量（线路名可能带引号、反斜杠） */
        internal fun jsonString(value: String): String = buildString {
            append('"')
            for (c in value) {
                when (c) {
                    '\\' -> append("\\\\")
                    '"' -> append("\\\"")
                    '\n' -> append("\\n")
                    '\r' -> append("\\r")
                    '\t' -> append("\\t")
                    else -> if (c.code < 0x20) {
                        append("\\u").append(c.code.toString(16).padStart(4, '0'))
                    } else {
                        append(c)
                    }
                }
            }
            append('"')
        }

        /** 取应答里的第一个 JSON 文档（单帧场景）；长应答请用 [LenzFrames.extractJsonDocuments] */
        fun extractJsonPayload(bytes: ByteArray): String? = extractJsonDocuments(bytes).firstOrNull()

        /** 长应答会被切成多帧下发，这里拿到按分片拼好的完整 JSON 列表 */
        fun extractJsonDocuments(bytes: ByteArray): List<String> =
            LenzFrames.extractJsonDocuments(bytes).mapNotNull { text ->
                val start = text.indexOf('{')
                val end = text.lastIndexOf('}')
                if (start == -1 || end <= start) null else text.substring(start, end + 1)
            }

        /** 第一个带指定数组字段的 JSON 文档（站表 / 车辆列表） */
        internal fun docWithList(docs: List<String>, key: String): JSONObject? {
            for (doc in docs) {
                val obj = try { JSONObject(doc) } catch (_: Exception) { null } ?: continue
                if (obj.optJSONArray(key) != null) return obj
            }
            return null
        }

        /**
         * 把 CMD 84 的 carPoses 解析成实时车辆列表。
         *
         * 服务器对同一台车的每次 GPS 上报都发一个新 carID（内部句柄，不是稳定车号），
         * 因此紧挨着的两条记录很可能是同一台车：按位置邻近（200 米内）去重，保留最靠前的一条。
         * 服务器的 distance 字段不可靠（可超过全程长度），原版 App 也不使用，故不展示。
         */
        internal fun parseLiveBuses(carPoses: JSONArray?, stopCount: Int): List<LiveBus> {
            if (carPoses == null) return emptyList()

            data class CarEntry(
                val carId: String,
                val inOut: Int,
                val staNO: Int,
                val distance: Int,
                val lat: Double,
                val lng: Double
            )

            val entries = mutableListOf<CarEntry>()
            for (i in 0 until carPoses.length()) {
                val cObj = carPoses.optJSONObject(i) ?: continue
                entries.add(
                    CarEntry(
                        carId = cObj.optInt("carID", i + 1).toString(),
                        inOut = cObj.optInt("inOut", 1), // 0: 停在 staNO 站，1: 已过 staNO 站、正驶向下一站
                        staNO = cObj.optInt("staNO", 1),
                        distance = cObj.optInt("distance", 0),
                        lat = cObj.optDouble("lat", 0.0),
                        lng = cObj.optDouble("lng", 0.0)
                    )
                )
            }

            // 保留最靠前的上报（站序大、距下一站近），其余 200 米内的视为同一台车的重复上报丢弃
            val kept = mutableListOf<CarEntry>()
            for (e in entries.sortedWith(compareByDescending<CarEntry> { it.staNO }.thenBy { it.distance })) {
                val isDuplicate = kept.any { k ->
                    val d = RouteProjectionMath.calculateDistanceMeters(e.lat, e.lng, k.lat, k.lng)
                    d != null && d <= 200
                }
                if (!isDuplicate) kept.add(e)
            }

            return kept.map { e ->
                // LiveBus.order 表示「正在接近/已停靠的目标站」：在站内就是 staNO，途中是 staNO + 1
                val targetOrder = if (e.inOut == 0) {
                    e.staNO
                } else {
                    (e.staNO + 1).coerceAtMost(stopCount.coerceAtLeast(1)).coerceAtLeast(1)
                }
                LiveBus(
                    busId = e.carId,
                    // 协议只给系统内部车号，对乘客没有意义，统一显示「车辆」
                    plateOrFleetNo = "车辆",
                    order = targetOrder,
                    isArrived = (e.inOut == 0),
                    distanceToTargetMeters = null,
                    wgsLat = e.lat,
                    wgsLng = e.lng
                )
            }
        }
    }

    /**
     * 下面两张表会被追踪轮询、首页、可达性并发探测同时读写，一律在 [lock] 里访问。
     * 锁里只做读写 map，不挂起、不发网络请求。
     */
    private val lock = SynchronizedObject()

    /** 线路运营信息（首末班 / 下一班发车），按线路 id 存；随查询顺带更新 */
    private val lineMeta = LinkedHashMap<String, LineMeta>()

    /** 取线路的首末班与下一班发车时间；没有就返回空串 */
    internal fun lineMetaOf(lineId: String): LineMeta = synchronized(lock) { lineMeta[lineId] } ?: LineMeta()

    private fun rememberLineMeta(lineId: String, firstTime: String, lastTime: String) {
        if (firstTime.isBlank() && lastTime.isBlank()) return
        synchronized(lock) {
            val old = lineMeta[lineId]
            lineMeta[lineId] = LineMeta(
                firstTime = firstTime.ifBlank { old?.firstTime.orEmpty() },
                lastTime = lastTime.ifBlank { old?.lastTime.orEmpty() },
                nextDeparture = old?.nextDeparture.orEmpty()
            )
            trimLineMeta()
        }
    }

    private fun rememberNextDeparture(lineId: String, nextDeparture: String) {
        synchronized(lock) {
            val old = lineMeta[lineId] ?: LineMeta()
            lineMeta[lineId] = old.copy(nextDeparture = nextDeparture)
            trimLineMeta()
        }
    }

    /** 调用方已持有 [lock] */
    private fun trimLineMeta() {
        while (lineMeta.size > 200) {
            lineMeta.remove(lineMeta.keys.first())
        }
    }

    /** 可达性探测结果缓存：cityName -> (是否在线, 探测时刻毫秒)；在 [lock] 里访问 */
    private val reachability = LinkedHashMap<String, Pair<Boolean, Long>>()

    /**
     * 探测某台城市服务器能不能连上。
     *
     * 掌上出行是「一个城市一台服务器」，服务器下线时查询只会得到空结果，
     * 用户会误以为「App 拿不到数据」。这里真连一次，用来在界面上把离线城市标出来。
     */
    suspend fun isServerReachable(city: TransitCity, ttlMs: Long = 3 * 60 * 1000L): Boolean {
        val ip = city.lenzServerIp ?: return true
        val port = city.lenzServerPort ?: return true
        if (!isKnownServer(ip, port)) return false
        val key = "${city.cityName}@$ip:$port"
        val now = Clock.System.now().toEpochMilliseconds()
        synchronized(lock) { reachability[key] }?.let { (online, at) ->
            if (now - at < ttlMs) return online
        }
        val online = lenzSocketProbe(ip, port, 2500)
        synchronized(lock) { reachability[key] = online to now }
        return online
    }

    /**
     * 解析一次检索要打的服务器：
     * - 选中的是朗斯城市 → 只打它自己的服务器；
     * - 选中的是地级市（如「濮阳」，朗斯没有独立服务器）→ 打该地级市下所有县级服务器（范县 / 清丰 / 台前…）。
     */
    suspend fun citiesForSearch(city: TransitCity, maxServers: Int = 4): List<TransitCity> {
        val name = ProvinceCityCatalog.cleanCityName(city.cityName.ifBlank { city.cityId.removePrefix("lz:") })
        if (name.isBlank()) return emptyList()
        return BUNDLED_LENZ_CITIES.filter {
            it.cityId == city.cityId || ProvinceCityCatalog.cleanCityName(it.cityName) == name || it.parentCity == name
        }.take(maxServers)
    }

    fun getCities(): List<TransitCity> = BUNDLED_LENZ_CITIES

    /**
     * 搜索线路
     */
    suspend fun searchLines(
        serverIp: String,
        serverPort: Int,
        keyword: String,
        /** 城市名：用来给线路补「几路车」编号 */
        cityName: String? = null
    ): List<BusLineSummary> {
        if (!isKnownServer(serverIp, serverPort)) return emptyList()
        val payload = """{"type":${searchTypeOf(keyword)},"content":${jsonString(keyword)}}"""
        val reqData = packFrame(83, payload)
        val respBytes = lenzSocketSendAndReceive(serverIp, serverPort, reqData) ?: return emptyList()
        val docs = extractJsonDocuments(respBytes)
        if (docs.isEmpty()) return emptyList()

        val routeGroups = LinkedHashMap<String, MutableList<BusLineDirection>>()

        for (doc in docs) {
            val root = try { JSONObject(doc) } catch (_: Exception) { continue }
            val routes = root.optJSONArray("Routes") ?: continue
            for (i in 0 until routes.length()) {
                val routeObj = routes.optJSONObject(i) ?: continue
                val rid = routeObj.optInt("rid", 0).toString()
                val upDown = routeObj.optInt("upDown", 0)
                val rname = routeObj.optString("rname", "")
                val fstname = routeObj.optString("fstname", "")
                val lstname = routeObj.optString("lstname", "")
                val firstTime = routeObj.optString("fdtime", "")
                val lastTime = routeObj.optString("ldtime", "")
                if (rid == "0" || rname.isBlank()) continue

                // 「1路 范县至王楼镇」：把线路号标出来，和车辆自编号区分开
                val displayName = displayRouteName(cityName, rname)
                val lineId = LenzIds.lineId(serverIp, serverPort, rid, upDown, displayName)
                rememberLineMeta(lineId, firstTime, lastTime)
                val dirs = routeGroups.getOrPut(displayName) { mutableListOf() }
                // 同一线路方向可能被多个分片重复下发
                if (dirs.any { it.direction == upDown }) continue
                dirs.add(
                    BusLineDirection(
                        lineId = lineId,
                        name = displayName,
                        lineNo = routeNumberFor(cityName, rname) ?: rname,
                        direction = upDown,
                        startStop = fstname,
                        endStop = lstname,
                        firstTime = firstTime,
                        lastTime = lastTime,
                        source = DataSourceType.LENZ
                    )
                )
            }
        }

        return routeGroups.map { (name, dirs) ->
            BusLineSummary(
                name = name,
                lineNo = name,
                directions = dirs,
                source = DataSourceType.LENZ
            )
        }
    }

    /**
     * 获取线路详情与站点列表，并融合实时到站车辆
     */
    suspend fun getLineDetail(
        lineRef: LenzIds.LineRef
    ): BusLineDetail {
        val (serverIp, serverPort, routeId, upDown, lineName) = lineRef
        require(isKnownServer(serverIp, serverPort)) { "未知的朗斯城市服务器" }

        // 1. 查询站点
        val stationPayload = """{"rid":${routeId.toIntOrNull() ?: 0},"updown":$upDown}"""
        val stationReq = packFrame(81, stationPayload)
        val stationResp = lenzSocketSendAndReceive(serverIp, serverPort, stationReq)
        val stationsArray = stationResp
            ?.let { docWithList(extractJsonDocuments(it), "stations") }
            ?.optJSONArray("stations")

        val stops = mutableListOf<BusStop>()
        if (stationsArray != null) {
            for (i in 0 until stationsArray.length()) {
                val sObj = stationsArray.optJSONObject(i) ?: continue
                val staNO = sObj.optInt("staNO", i + 1)
                val staName = sObj.optString("staName", "")
                val staLat = sObj.optDouble("staLat", 0.0) / 1000000.0
                val staLng = sObj.optDouble("staLng", 0.0) / 1000000.0
                stops.add(
                    BusStop(
                        stopId = LenzIds.stopId(serverIp, serverPort, staNO.toString(), staName),
                        name = staName,
                        order = staNO,
                        wgsLat = staLat,
                        wgsLng = staLng
                    )
                )
            }
        }

        // 2. 查询实时车辆位置
        val busPayload = """{"rid":${routeId.toIntOrNull() ?: 0},"upDown":$upDown,"staNO":${stops.size},"number":0}"""
        val busReq = packFrame(84, busPayload)
        val busResp = lenzSocketSendAndReceive(serverIp, serverPort, busReq)
        val busDocs = busResp?.let { extractJsonDocuments(it) }.orEmpty()
        val busDoc = docWithList(busDocs, "carPoses")
        val carPoses = busDoc?.optJSONArray("carPoses")
        // 下一班计划发车时间，和原版掌上出行 App 一样从车载数据里带回来
        val nextDeparture = busDoc?.optString("ndTime", "").orEmpty().trim()
        if (nextDeparture.isNotBlank()) {
            rememberNextDeparture(lineRef.lineId(), nextDeparture)
        }

        val liveBuses = parseLiveBuses(carPoses, stops.size)

        val firstStop = stops.firstOrNull()?.name.orEmpty()
        val lastStop = stops.lastOrNull()?.name.orEmpty()

        val meta = lineMetaOf(lineRef.lineId())
        val direction = BusLineDirection(
            lineId = lineRef.lineId(),
            name = lineName,
            lineNo = lineName,
            direction = upDown,
            startStop = firstStop,
            endStop = lastStop,
            firstTime = meta.firstTime,
            lastTime = meta.lastTime,
            source = DataSourceType.LENZ
        )

        // 反方向条目：只给 id 和起终点（反方向的站表等切过去再查）
        val reversedRef = lineRef.reversed()
        val reverseDirection = direction.copy(
            lineId = reversedRef.lineId(),
            direction = reversedRef.upDown,
            startStop = lastStop,
            endStop = firstStop
        )

        return BusLineDetail(
            line = direction,
            reverseDirection = reverseDirection,
            stops = stops,
            buses = liveBuses,
            operatingState = if (liveBuses.isNotEmpty()) LineOperatingState.RUNNING else LineOperatingState.WAITING,
            nextDepartureFromStart = nextDeparture.ifBlank { null }
        )
    }
}
