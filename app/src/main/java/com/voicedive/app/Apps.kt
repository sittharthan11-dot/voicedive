package com.voicedive.app

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri

/** Finding and launching apps and links. */
object Apps {
    const val CHROME = "com.android.chrome"
    const val YOUTUBE = "com.google.android.youtube"

    fun list(ctx: Context): List<Pair<String, String>> {
        val pm = ctx.packageManager
        return pm.queryIntentActivities(
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0
        ).map { Pair(it.loadLabel(pm).toString(), it.activityInfo.packageName) }
    }

    /** App names, for understanding speech. Kept for ten minutes: reading them all takes a moment. */
    fun labels(ctx: Context): List<String> {
        val now = android.os.SystemClock.elapsedRealtime()
        if (names.isEmpty() || now - namesAt > 600_000) {
            names = list(ctx).map { it.first }.distinct().sorted()
            namesAt = now
        }
        return names
    }

    @Volatile private var names: List<String> = emptyList()
    @Volatile private var namesAt = 0L

    /** Returns (label, package) of the best-matching installed app, or null. */
    fun find(ctx: Context, name: String): Pair<String, String>? {
        val q = name.lowercase().trim().removePrefix("the ").removeSuffix(" app").trim()
        if (q.isEmpty()) return null
        val apps = list(ctx)
        return apps.firstOrNull { it.first.lowercase() == q }
            ?: apps.firstOrNull { it.first.lowercase().startsWith(q) }
            ?: apps.firstOrNull { it.first.lowercase().contains(q) }
            ?: apps.firstOrNull { it.first.length >= 3 && q.contains(it.first.lowercase()) }
    }

    fun launch(ctx: Context, pkg: String): Boolean {
        val i = ctx.packageManager.getLaunchIntentForPackage(pkg) ?: return false
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return start(ctx, i)
    }

    fun view(ctx: Context, url: String, pkg: String?): Boolean {
        val fixed = if (url.contains("://")) url else "https://$url"
        val i = Intent(Intent.ACTION_VIEW, Uri.parse(fixed)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (pkg != null) {
            i.setPackage(pkg)
            if (start(ctx, i)) return true
            i.setPackage(null)
        }
        return start(ctx, i)
    }

    fun webSearch(ctx: Context, query: String, pkg: String?): Boolean =
        view(ctx, "https://www.google.com/search?q=" + Uri.encode(query), pkg)

    fun start(ctx: Context, i: Intent): Boolean = try {
        if (i.flags and Intent.FLAG_ACTIVITY_NEW_TASK == 0) i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        ctx.startActivity(i)
        true
    } catch (e: ActivityNotFoundException) {
        false
    } catch (e: SecurityException) {
        false
    }
}
