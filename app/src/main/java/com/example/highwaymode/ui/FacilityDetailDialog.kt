package com.example.highwaymode.ui

import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import com.example.highwaymode.core.engine.FacilityView
import com.example.highwaymode.core.facility.Amenity
import com.example.highwaymode.core.facility.FacilityType
import com.example.highwaymode.data.Prefs
import com.example.highwaymode.data.UserCameraStore
import com.example.highwaymode.engine.EngineHost
import java.util.Calendar
import java.util.Locale

/** 施設の説明文（スマホのダイアログと車載画面の詳細で共用） */
object FacilityText {

    /** 「2025-08」→「2025年8月の情報」。古いものは、撤去されているかもしれないと添える */
    private fun checkedText(ym: String): String {
        val y = ym.substringBefore('-').toIntOrNull() ?: return ym
        val m = ym.substringAfter('-').toIntOrNull() ?: return ym
        val old = Calendar.getInstance().get(Calendar.YEAR) - y >= 5
        return "${y}年${m}月の情報" + if (old) "（古い情報です。撤去されていることがあります）" else ""
    }

    /** (項目, 内容) の一覧 */
    fun lines(f: FacilityView): List<Pair<String, String>> {
        val out = ArrayList<Pair<String, String>>()
        out.add("種別" to (f.type.label + if (f.typeInferred) "（道路形状から推定）" else ""))
        out.add("距離" to if (f.aroundHere) "この付近" else "${Formats.distanceOf(f)}（${Formats.duration(f.travelSec)}）")
        if (f.type == FacilityType.CAMERA) {
            f.maxspeedKmh?.let { out.add("取締速度" to "${it}km/h") }
            val kind = if (f.semiFixed) "半固定式（持ち運べる機械を、ときどき置く場所）" else null
            listOfNotNull(kind, f.cameraType).joinToString("・").takeIf { it.isNotEmpty() }?.let { out.add("種類" to it) }
            f.positionErrorM?.let { out.add("位置" to "おおよその位置です（${it}m ほどずれていることがあります）") }
            f.checkedYm?.let { out.add("確認" to checkedText(it)) }
            out.add("情報元" to if (f.userDefined) "利用者の登録" else if (f.supplemented) "公開された情報（報道など）" else "OpenStreetMap")
            return out
        }
        if (f.noExit) out.add("出口" to "この方向には出口がありません（反対方向だけに出口のある IC）")
        // 案内を出しているナビのアプリの名前（v2.16 から Google マップ以外のアプリもある）
        val navApp = com.example.highwaymode.engine.EngineHost.latest?.nav?.source ?: "ナビ"
        if (f.navExit) out.add("ナビ" to "${navApp}の案内で、ここで降ります")
        else f.navNote?.let { out.add("ナビ" to "${navApp}の案内: ${it.removePrefix("→ ")}") }
        out.add((if (f.noExit) "通過予定" else "到着予定") to if (f.closedBefore) "手前に通行止めの情報あり（参考 ${Formats.clock(f.etaEpochMs)}）" else "${Formats.clock(f.etaEpochMs)}（${Formats.remaining(f.etaEpochMs)}）")
        if (f.jamBeforeM >= 200) out.add("手前の渋滞" to Formats.distance(f.jamBeforeM))
        if (f.slowBeforeM >= 300) out.add("手前の混雑" to Formats.distance(f.slowBeforeM))
        f.trafficNote?.let { out.add("交通情報" to it) }
        f.exitRef?.let { out.add("出口番号" to it) }
        f.destination?.let { out.add((if (f.type == FacilityType.JCT) "接続" else "方面") to it) }
        f.directionNote?.let { out.add("上下線" to it) }
        if (f.etcOnly) {
            out.add("ETC専用" to ("はい" + (f.etcReason?.let { "（$it）" } ?: "")))
        } else if (f.type.isExit) {
            out.add("ETC専用" to "情報なし（一般レーンあり、または未登録）")
        }
        if (f.type.isRestArea || f.amenities.isNotEmpty()) {
            val described = HashSet<Amenity>()
            val items = ArrayList<String>()
            for (p in f.pois) {
                items.add(p.describe())
                described.add(p.amenity)
            }
            for (a in f.amenities) if (a !in described) items.add(a.label)
            if (items.isNotEmpty()) out.add("設備" to items.joinToString("、"))
        }
        return out
    }
}

/** 施設をタップしたときの詳細表示 */
object FacilityDetailDialog {

    /** 登録したオービスを消す・地図データのオービスを「表示しない」にするボタン（v2.30） */
    private fun addCameraButton(b: AlertDialog.Builder, activity: Activity, f: FacilityView) {
        val id = f.id.removePrefix("c").toLongOrNull() ?: return
        fun ask(message: String, ok: String, done: String, action: () -> Unit) {
            AlertDialog.Builder(activity, AppTheme.dialogTheme)
                .setMessage(message)
                .setPositiveButton(ok) { _, _ ->
                    action()
                    EngineHost.reloadUserCameras()
                    Toast.makeText(activity, done, Toast.LENGTH_SHORT).show()
                }
                .setNegativeButton("キャンセル", null)
                .show()
        }
        if (f.userDefined) {
            b.setNegativeButton("登録を削除") { _, _ ->
                ask("この地点の登録を削除しますか？", "削除", "登録を削除しました") { UserCameraStore(activity).remove(id) }
            }
        } else {
            b.setNegativeButton("表示しない") { _, _ ->
                ask(
                    "このオービスを、画面にも音声案内にも出さないようにします（撤去されているときなど）。\n\n設定の「オービス」から、いつでも元に戻せます。",
                    "表示しない", "表示しないようにしました"
                ) {
                    val p = Prefs(activity)
                    p.hiddenCameras = p.hiddenCameras + id
                }
            }
        }
    }

    fun show(activity: Activity, f: FacilityView) {
        val sb = StringBuilder()
        for ((k, v) in FacilityText.lines(f)) {
            if (k == "設備") {
                sb.append("\n設備：\n")
                for (item in v.split("、")) sb.append("・").append(item).append('\n')
            } else sb.append(k).append("：").append(v).append('\n')
        }
        sb.append('\n')
        sb.append(String.format(Locale.US, "位置：%.5f, %.5f\n", f.lat, f.lon))
        if (f.type == FacilityType.CAMERA) {
            if (!f.userDefined) sb.append("\n※ 位置が違うときは、その場所を通るときに登録すると、登録した位置に置き換わります。")
            sb.append("\n※ 速度取締機の位置は OpenStreetMap・公開された情報・利用者の登録によるもので、すべてを網羅していません。撤去されていることもあります。制限速度を守って走行してください。")
        } else {
            sb.append("\n※ 施設・設備は OpenStreetMap の登録内容です。営業時間や工事規制などの最新情報は道路会社の案内をご確認ください。")
        }

        val b = AlertDialog.Builder(activity, AppTheme.dialogTheme)
            .setTitle(f.displayName)
            .setMessage(sb.toString())
            .setPositiveButton("閉じる", null)
            .setNeutralButton("地図で開く") { _, _ ->
                val label = Uri.encode(f.displayName)
                val uri = Uri.parse("geo:${f.lat},${f.lon}?q=${f.lat},${f.lon}($label)")
                try {
                    activity.startActivity(Intent(Intent.ACTION_VIEW, uri))
                } catch (e: ActivityNotFoundException) {
                    // 地図アプリが無い
                }
            }
        if (f.type == FacilityType.CAMERA) addCameraButton(b, activity, f)
        b.show()
    }
}
