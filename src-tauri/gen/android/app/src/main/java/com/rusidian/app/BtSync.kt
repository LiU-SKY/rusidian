package com.rusidian.app

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Bluetooth sync with the paired PC: the phone's half of
 * `core/src/btsync` (same frames, messages and proofs — see `proto.rs`).
 *
 * The phone connects to the PC's RFCOMM service and, after the handshake,
 * does what the PC asks: list its files, send one, store one, delete one
 * (into the vault's `.trash`). The PC decides what to sync. Runs without the
 * app's window too (from [BtSyncJob]), so it is plain Kotlin on files.
 */
object BtSync {
    val SERVICE: UUID = UUID.fromString("8d3f2a61-4b7e-4c59-9a1e-52757369646e")
    private const val VERSION = 1
    private const val MAX_FRAME = 64 shl 20
    private const val PREFS = "rusidian_bt"

    private val busy = AtomicBoolean(false)
    private val random = SecureRandom()

    /** Must match `startup_vault` on the Rust side (data dir/vault). */
    fun vault(context: Context): File = File(context.dataDir, "vault")

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** This phone's id, made once. */
    fun deviceId(context: Context): String {
        val p = prefs(context)
        p.getString("device", null)?.let { return it }
        val id = hex(randomBytes(8))
        p.edit().putString("device", id).apply()
        return id
    }

    fun pairedAddress(context: Context): String? = prefs(context).getString("pc_address", null)
    fun autoSync(context: Context): Boolean = prefs(context).getBoolean("auto", true)

    fun setAuto(context: Context, on: Boolean) {
        prefs(context).edit().putBoolean("auto", on).apply()
        if (on && pairedAddress(context) != null) BtSyncJob.schedule(context) else BtSyncJob.cancel(context)
    }

    fun unpair(context: Context) {
        prefs(context).edit()
            .remove("pc_address").remove("pc_name").remove("pc_id").remove("secret").remove("vault_name")
            .remove("last_sync").remove("last_result").remove("last_ok")
            .apply()
        BtSyncJob.cancel(context)
    }

    fun hasPermission(context: Context): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            context.checkSelfPermission(android.Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED

    fun adapter(context: Context): BluetoothAdapter? =
        context.getSystemService(BluetoothManager::class.java)?.adapter

    fun status(context: Context): JSONObject {
        val p = prefs(context)
        val adapter = adapter(context)
        val o = JSONObject()
        o.put("supported", adapter != null)
        o.put("permission", hasPermission(context))
        o.put("enabled", hasPermission(context) && adapter?.isEnabled == true)
        o.put("paired", p.getString("pc_address", null) != null)
        o.put("pc_name", p.getString("pc_name", null))
        o.put("pc_address", p.getString("pc_address", null))
        o.put("vault_name", p.getString("vault_name", null))
        o.put("auto", autoSync(context))
        o.put("busy", busy.get())
        if (p.contains("last_sync")) o.put("last_sync", p.getLong("last_sync", 0))
        o.put("last_result", p.getString("last_result", null))
        o.put("last_ok", p.getBoolean("last_ok", true))
        return o
    }

    /** Devices paired in the phone's Bluetooth settings, computers first. */
    @SuppressLint("MissingPermission")
    fun devices(context: Context): JSONArray {
        val arr = JSONArray()
        if (!hasPermission(context)) return arr
        val bonded = adapter(context)?.bondedDevices ?: return arr
        val list = bonded.map { d ->
            val computer = d.bluetoothClass?.majorDeviceClass == android.bluetooth.BluetoothClass.Device.Major.COMPUTER
            Triple(d, d.name ?: d.address, computer)
        }.sortedWith(compareBy({ !it.third }, { it.second }))
        for ((d, name, computer) in list) {
            val o = JSONObject()
            o.put("address", d.address)
            o.put("name", name)
            o.put("computer", computer)
            arr.put(o)
        }
        return arr
    }

    class Failure(message: String) : Exception(message)

    /** Pair with the PC at [address] using the code it shows, then sync. */
    fun pair(context: Context, address: String, code: String): JSONObject {
        val digits = code.filter { it.isDigit() }
        if (digits.length != 6) throw Failure("PC에 보이는 6자리 숫자를 입력하세요.")
        return run(context, address, pairing = true, key = sha256("rusidian-pair:$digits".toByteArray()))
    }

    /** Sync with the paired PC now, if it is in reach. */
    fun sync(context: Context): JSONObject {
        val p = prefs(context)
        val address = p.getString("pc_address", null) ?: throw Failure("아직 PC와 연결하지 않았습니다.")
        val secret = unhex(p.getString("secret", "") ?: "") ?: throw Failure("PC와 다시 연결하세요.")
        return run(context, address, pairing = false, key = secret)
    }

    private fun run(context: Context, address: String, pairing: Boolean, key: ByteArray): JSONObject {
        if (!hasPermission(context)) throw Failure("블루투스 권한을 허용하세요.")
        val adapter = adapter(context) ?: throw Failure("이 휴대폰에 블루투스가 없습니다.")
        if (!adapter.isEnabled) throw Failure("블루투스를 켜세요.")
        if (!busy.compareAndSet(false, true)) throw Failure("이미 동기화하는 중입니다.")
        try {
            val result = session(context, adapter.getRemoteDevice(address), pairing, key)
            record(context, true, result.optString("text"))
            return result
        } catch (e: Failure) {
            if (!pairing) record(context, false, e.message ?: "")
            throw e
        } catch (e: IOException) {
            val msg = "PC에 연결하지 못했습니다. PC가 켜져 있고 Rusidian이 실행 중인지, 가까이 있는지 확인하세요."
            if (!pairing) record(context, false, msg)
            throw Failure(msg)
        } finally {
            busy.set(false)
        }
    }

    private fun record(context: Context, ok: Boolean, text: String) {
        prefs(context).edit()
            .putLong("last_sync", System.currentTimeMillis())
            .putString("last_result", text)
            .putBoolean("last_ok", ok)
            .apply()
    }

    @SuppressLint("MissingPermission")
    private fun session(context: Context, device: BluetoothDevice, pairing: Boolean, key: ByteArray): JSONObject {
        val socket: BluetoothSocket = device.createRfcommSocketToServiceRecord(SERVICE)
        socket.use { s ->
            s.connect()
            val input = DataInputStream(BufferedInputStream(s.inputStream))
            val output = DataOutputStream(BufferedOutputStream(s.outputStream))
            val nonce = hex(randomBytes(16))
            send(output, JSONObject()
                .put("t", "hello").put("v", VERSION).put("device", deviceId(context))
                .put("name", Build.MODEL ?: "Android").put("mode", if (pairing) "pair" else "sync").put("nonce", nonce))
            val challenge = expect(input, "challenge")
            val pcNonce = challenge.getString("nonce")
            send(output, JSONObject().put("t", "proof").put("mac", mac(key, "rusidian-phone", pcNonce, nonce)))
            val ok = expect(input, "ok")
            if (!MessageDigest.isEqual(ok.getString("mac").toByteArray(), mac(key, "rusidian-pc", nonce, pcNonce).toByteArray())) {
                throw Failure("PC를 확인하지 못했습니다. 다시 연결하세요.")
            }
            if (pairing) {
                val secret = ok.optString("secret", "")
                if (unhex(secret)?.size != 32) throw Failure("PC가 연결 정보를 보내지 않았습니다.")
                prefs(context).edit()
                    .putString("pc_address", device.address)
                    .putString("pc_name", challenge.optString("name", device.address))
                    .putString("pc_id", challenge.optString("pc"))
                    .putString("secret", secret)
                    .apply()
                if (autoSync(context)) BtSyncJob.schedule(context)
            }
            prefs(context).edit().putString("vault_name", ok.optString("vault")).apply()
            return serve(context, input, output)
        }
    }

    /** Answer the PC's requests until it says bye. */
    private fun serve(context: Context, input: DataInputStream, output: DataOutputStream): JSONObject {
        val root = vault(context)
        root.mkdirs()
        val files = Files(context, root)
        while (true) {
            val msg = recv(input)
            when (msg.getString("t")) {
                "list" -> send(output, JSONObject().put("t", "files").put("files", files.list()))
                "get" -> {
                    val path = msg.getString("p")
                    val data = files.file(path).readBytes()
                    send(output, JSONObject().put("t", "data").put("p", path))
                    sendBytes(output, data)
                }
                "put" -> {
                    val data = recvBytes(input)
                    files.write(msg.getString("p"), data)
                    send(output, JSONObject().put("t", "done"))
                }
                "del" -> {
                    files.trash(msg.getString("p"))
                    send(output, JSONObject().put("t", "done"))
                }
                "bye" -> {
                    files.saveCache()
                    val summary = msg.getJSONObject("summary")
                    return JSONObject().put("summary", summary).put("text", describe(summary))
                }
                "error" -> throw Failure(msg.optString("msg"))
                else -> throw Failure("알 수 없는 요청입니다.")
            }
        }
    }

    /** Same wording as `Summary::describe` on the PC. */
    private fun describe(s: JSONObject): String {
        val parts = mutableListOf<String>()
        val received = s.optInt("received")
        val sent = s.optInt("sent")
        val deleted = s.optInt("deleted_here") + s.optInt("deleted_there")
        val conflicts = s.optJSONArray("conflicts")?.length() ?: 0
        if (received > 0) parts.add("PC로 ${received}개 보냄")
        if (sent > 0) parts.add("PC에서 ${sent}개 받음")
        if (deleted > 0) parts.add("${deleted}개 삭제")
        if (conflicts > 0) parts.add("충돌 사본 ${conflicts}개")
        return if (parts.isEmpty()) "바뀐 파일 없음" else parts.joinToString(", ")
    }

    // ------------------------------------------------------------ files

    /** The vault's files as the PC sees them, with cached hashes. */
    private class Files(context: Context, val root: File) {
        private val canonical = root.canonicalPath + File.separator
        private val cacheFile = File(File(context.dataDir, "bt-sync"), "hashes.json")
        private val cache = try { JSONObject(cacheFile.readText()) } catch (_: Exception) { JSONObject() }
        private val junk = setOf(".DS_Store", "Thumbs.db", "desktop.ini")

        fun file(path: String): File {
            val parts = path.split('/')
            if (parts.any { it.isEmpty() || it == "." || it == ".." || it.contains('\\') || it.contains(':') }) {
                throw Failure("잘못된 경로: $path")
            }
            val f = File(root, path)
            if (!f.canonicalPath.startsWith(canonical)) throw Failure("잘못된 경로: $path")
            return f
        }

        fun list(): JSONArray {
            val arr = JSONArray()
            val seen = HashSet<String>()
            fun walk(dir: File, rel: String) {
                val children = dir.listFiles() ?: return
                for (c in children) {
                    val path = if (rel.isEmpty()) c.name else "$rel/${c.name}"
                    if (c.isDirectory) {
                        if (path != ".trash" && c.name != ".git") walk(c, path)
                    } else if (c.isFile && c.name !in junk && !c.name.endsWith(".rusidian-sync")) {
                        val hash = hash(path, c) ?: continue
                        seen.add(path)
                        arr.put(JSONObject().put("p", path).put("s", c.length()).put("h", hash))
                    }
                }
            }
            walk(root, "")
            val stale = cache.keys().asSequence().filter { it !in seen }.toList()
            stale.forEach { cache.remove(it) }
            return arr
        }

        private fun hash(path: String, f: File): String? {
            val stamp = "${f.length()}:${f.lastModified()}"
            val cached = cache.optJSONObject(path)
            if (cached != null && cached.optString("stamp") == stamp) return cached.getString("h")
            val h = try { hex(sha256(f.readBytes())) } catch (_: IOException) { return null }
            cache.put(path, JSONObject().put("stamp", stamp).put("h", h))
            return h
        }

        fun write(path: String, data: ByteArray) {
            val f = file(path)
            f.parentFile?.mkdirs()
            val tmp = File(f.parentFile, ".${f.name}.rusidian-sync")
            tmp.writeBytes(data)
            if (!tmp.renameTo(f)) {
                tmp.delete()
                throw Failure("$path 을(를) 저장하지 못했습니다.")
            }
        }

        /** Like Obsidian mobile: deleted files go to the vault's `.trash`. */
        fun trash(path: String) {
            val f = file(path)
            if (!f.exists()) return
            val dir = File(root, ".trash")
            dir.mkdirs()
            val dot = f.name.lastIndexOf('.')
            val (stem, ext) = if (dot > 0) f.name.substring(0, dot) to f.name.substring(dot) else f.name to ""
            var dest = File(dir, f.name)
            var n = 1
            while (dest.exists()) dest = File(dir, "$stem ${n++}$ext")
            if (!f.renameTo(dest)) throw Failure("$path 을(를) 지우지 못했습니다.")
            cache.remove(path)
        }

        fun saveCache() {
            try {
                cacheFile.parentFile?.mkdirs()
                cacheFile.writeText(cache.toString())
            } catch (_: IOException) {
            }
        }
    }

    // ----------------------------------------------------------- frames

    private fun send(out: DataOutputStream, msg: JSONObject) = sendBytes(out, msg.toString().toByteArray(Charsets.UTF_8))

    private fun sendBytes(out: DataOutputStream, data: ByteArray) {
        out.writeInt(data.size)
        out.write(data)
        out.flush()
    }

    private fun recvBytes(input: DataInputStream): ByteArray {
        val len = input.readInt()
        if (len < 0 || len > MAX_FRAME) throw Failure("잘못된 데이터를 받았습니다.")
        val buf = ByteArray(len)
        input.readFully(buf)
        return buf
    }

    private fun recv(input: DataInputStream): JSONObject = JSONObject(String(recvBytes(input), Charsets.UTF_8))

    private fun expect(input: DataInputStream, type: String): JSONObject {
        val msg = recv(input)
        return when (msg.getString("t")) {
            type -> msg
            "error" -> throw Failure(msg.optString("msg"))
            else -> throw Failure("PC의 응답을 이해하지 못했습니다. 양쪽 Rusidian 버전을 맞춰 주세요.")
        }
    }

    // ----------------------------------------------------------- crypto

    private fun randomBytes(n: Int): ByteArray = ByteArray(n).also { random.nextBytes(it) }

    fun sha256(data: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(data)

    /** `HMAC-SHA256(key, "label|a|b")` as hex, as `auth::mac` on the PC. */
    fun mac(key: ByteArray, label: String, a: String, b: String): String {
        val m = Mac.getInstance("HmacSHA256")
        m.init(SecretKeySpec(key, "HmacSHA256"))
        return hex(m.doFinal("$label|$a|$b".toByteArray(Charsets.UTF_8)))
    }

    fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it.toInt() and 0xff) }

    fun unhex(s: String): ByteArray? {
        if (s.length % 2 != 0) return null
        return try {
            ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
        } catch (_: NumberFormatException) {
            null
        }
    }
}
