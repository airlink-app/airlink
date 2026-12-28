package com.airlink.people

import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
import com.airlink.R
import com.airlink.ui.MainActivity
import androidx.core.app.Person as SystemPerson

/** Puts paired devices straight into the system Share menu. */
object ShareTargets {
    private const val CATEGORY = "com.airlink.category.SEND"

    fun publish(context: Context, people: List<Person>) {
        runCatching {
            ShortcutManagerCompat.removeAllDynamicShortcuts(context)
            ShortcutManagerCompat.removeLongLivedShortcuts(
                context,
                ShortcutManagerCompat.getShortcuts(context, ShortcutManagerCompat.FLAG_MATCH_CACHED)
                    .map { it.id }.filterNot { id -> people.any { it.id == id } },
            )
            people.take(4).forEach { person ->
                val name = person.name.ifBlank { "AirLink" }
                val icon = picture(person.avatar) ?: IconCompat.createWithResource(context, R.drawable.ic_launcher)
                ShortcutManagerCompat.pushDynamicShortcut(
                    context,
                    ShortcutInfoCompat.Builder(context, person.id)
                        .setShortLabel(name)
                        .setIcon(icon)
                        .setIntent(Intent(context, MainActivity::class.java).setAction(Intent.ACTION_VIEW))
                        .setCategories(setOf(CATEGORY))
                        .setLongLived(true)
                        .setPerson(SystemPerson.Builder().setName(name).build())
                        .build(),
                )
            }
        }
    }

    /** Pictures come from other devices, so check the size before decoding. */
    private fun picture(bytes: ByteArray?): IconCompat? {
        if (bytes == null) return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth !in 1..512 || bounds.outHeight !in 1..512) return null
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.let(IconCompat::createWithBitmap)
    }
}
