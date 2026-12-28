package com.airlink.people

import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import com.airlink.core.Protocol
import com.airlink.core.deviceId
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.Signature
import java.security.spec.ECGenParameterSpec

/** One identity per install: a key that never leaves this device's keystore. */
class Identity {
    private val alias = "airlink-identity"
    private val keys = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    init {
        if (!keys.containsAlias(alias)) {
            KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore").apply {
                initialize(
                    KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN)
                        .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                        .setDigests(KeyProperties.DIGEST_SHA256)
                        .build(),
                )
            }.generateKeyPair()
        }
    }

    val publicKey: ByteArray = keys.getCertificate(alias).publicKey.encoded
    val id: String = deviceId(publicKey)

    fun sign(data: ByteArray): ByteArray = Signature.getInstance("SHA256withECDSA").run {
        initSign(keys.getKey(alias, null) as PrivateKey)
        update(data)
        sign()
    }
}

enum class Visibility { Off, Paired, Everyone }

class Person(val id: String, val name: String, val avatar: ByteArray?)

/** My profile and the devices paired before, kept on this phone only. */
class People(private val context: Context) {
    private val prefs = context.getSharedPreferences("people", Context.MODE_PRIVATE)

    private val _profile = MutableStateFlow(
        Person("me", prefs.getString("name", null) ?: Build.MODEL.take(30), decode(prefs.getString("avatar", null))),
    )
    val profile = _profile.asStateFlow()

    private val _paired = MutableStateFlow(load())
    val paired = _paired.asStateFlow()

    var onMinutes: Int
        get() = prefs.getInt("minutes", 3)
        set(value) = prefs.edit().putInt("minutes", value).apply()

    var visibility: Visibility
        get() = Visibility.entries.getOrElse(prefs.getInt("visibility", 0)) { Visibility.Off }
        set(value) = prefs.edit().putInt("visibility", value.ordinal).apply()

    init {
        ShareTargets.publish(context, _paired.value)
    }

    var turbo: Boolean
        get() = prefs.getBoolean("turbo", false)
        set(value) = prefs.edit().putBoolean("turbo", value).apply()

    /** Speed test: connect with the one-to-many mode that group send needs. */
    var groupTest: Boolean
        get() = prefs.getBoolean("groupTest", false)
        set(value) = prefs.edit().putBoolean("groupTest", value).apply()

    fun rename(name: String) {
        val clean = name.replace("|", "").take(30)
        _profile.value = Person("me", clean, _profile.value.avatar)
        if (clean.isNotBlank()) prefs.edit().putString("name", clean).apply()
    }

    /** Only the profile picture is resized. Transferred files are never touched. */
    fun setAvatar(uri: Uri): Boolean = runCatching {
        val source = ImageDecoder.createSource(context.contentResolver, uri)
        val bitmap = ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
            val scale = 192f / minOf(info.size.width, info.size.height)
            if (scale < 1f) {
                decoder.setTargetSize((info.size.width * scale).toInt(), (info.size.height * scale).toInt())
            }
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        }
        val side = minOf(bitmap.width, bitmap.height)
        val square = Bitmap.createBitmap(bitmap, (bitmap.width - side) / 2, (bitmap.height - side) / 2, side, side)
        val out = ByteArrayOutputStream()
        square.compress(Bitmap.CompressFormat.JPEG, 80, out)
        val bytes = out.toByteArray()
        check(bytes.size <= Protocol.MAX_AVATAR)
        prefs.edit().putString("avatar", encode(bytes)).apply()
        _profile.value = Person("me", _profile.value.name, bytes)
    }.isSuccess

    fun isPaired(id: String) = _paired.value.any { it.id == id }

    fun save(person: Person) = store(listOf(person) + _paired.value.filterNot { it.id == person.id })

    fun forget(id: String) = store(_paired.value.filterNot { it.id == id })

    private fun store(list: List<Person>) {
        val json = JSONArray()
        list.take(50).forEach {
            json.put(JSONObject().put("id", it.id).put("name", it.name).put("avatar", it.avatar?.let(::encode) ?: ""))
        }
        prefs.edit().putString("paired", json.toString()).apply()
        _paired.value = list.take(50)
        ShareTargets.publish(context, _paired.value)
    }

    private fun load(): List<Person> = runCatching {
        val json = JSONArray(prefs.getString("paired", "[]"))
        List(json.length()) {
            val o = json.getJSONObject(it)
            Person(o.getString("id"), o.getString("name"), decode(o.optString("avatar")))
        }
    }.getOrDefault(emptyList())

    private fun encode(bytes: ByteArray) = Base64.encodeToString(bytes, Base64.NO_WRAP)
    private fun decode(text: String?): ByteArray? =
        text?.takeIf { it.isNotEmpty() }?.let { Base64.decode(it, Base64.NO_WRAP) }
}
