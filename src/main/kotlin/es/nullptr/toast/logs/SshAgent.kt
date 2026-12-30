package es.nullptr.toast.logs

import com.intellij.openapi.util.SystemInfo
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.channels.Channels
import java.nio.channels.SocketChannel
import java.security.MessageDigest
import java.util.Base64

class SshAgent(private val input: InputStream, private val output: OutputStream, private val connection: Closeable) : Closeable {
	class Key(val blob: ByteArray, val comment: String)

	fun keys(): List<Key> {
		val answer = ask(REQUEST_KEYS) {} ?: return emptyList()
		if (answer.readUnsignedByte() != KEYS) return emptyList()
		return List(answer.readInt().coerceIn(0, 1000)) { Key(answer.readBytes(), String(answer.readBytes())) }.filter { DataInputStream(it.blob.inputStream()).readBytes().contentEquals(TYPE) }
	}

	fun sign(key: Key, text: String, namespace: String): String? {
		val signed = bytes {
			write(MAGIC)
			writeBytes(namespace.toByteArray())
			writeBytes(ByteArray(0))
			writeBytes(HASH.toByteArray())
			writeBytes(MessageDigest.getInstance("SHA-512").digest(text.toByteArray()))
		}
		val answer = ask(SIGN) {
			writeBytes(key.blob)
			writeBytes(signed)
			writeInt(0)
		} ?: return null
		if (answer.readUnsignedByte() != SIGNATURE) return null
		val signature = answer.readBytes()
		val whole = bytes {
			write(MAGIC)
			writeInt(1)
			writeBytes(key.blob)
			writeBytes(namespace.toByteArray())
			writeBytes(ByteArray(0))
			writeBytes(HASH.toByteArray())
			writeBytes(signature)
		}
		return "-----BEGIN SSH SIGNATURE-----\n" + Base64.getMimeEncoder(70, byteArrayOf('\n'.code.toByte())).encodeToString(whole) + "\n-----END SSH SIGNATURE-----\n"
	}

	private fun ask(type: Int, content: DataOutputStream.() -> Unit): DataInputStream? {
		val message = bytes {
			writeByte(type)
			content()
		}
		output.write(bytes { writeBytes(message) })
		output.flush()
		return DataInputStream((DataInputStream(input).readBytes().takeIf { it.isNotEmpty() } ?: return null).inputStream())
	}

	override fun close() = connection.close()

	companion object {
		private const val REQUEST_KEYS = 11
		private const val KEYS = 12
		private const val SIGN = 13
		private const val SIGNATURE = 14
		private const val HASH = "sha512"
		private val MAGIC = "SSHSIG".toByteArray()
		private val TYPE = "ssh-ed25519".toByteArray()

		private fun bytes(content: DataOutputStream.() -> Unit): ByteArray = ByteArrayOutputStream().also { DataOutputStream(it).content() }.toByteArray()

		private fun DataOutputStream.writeBytes(bytes: ByteArray) {
			writeInt(bytes.size)
			write(bytes)
		}

		private fun DataInputStream.readBytes(): ByteArray {
			val size = readInt()
			if (size !in 0..(1 shl 20)) throw IOException("The ssh-agent sent something else")
			return ByteArray(size).also(::readFully)
		}

		fun connect(address: String? = System.getenv("SSH_AUTH_SOCK")?.takeIf { it.isNotEmpty() }): SshAgent {
			if (SystemInfo.isWindows) {
				val pipe = RandomAccessFile(address?.takeIf { it.startsWith("\\\\.\\pipe\\") } ?: "\\\\.\\pipe\\openssh-ssh-agent", "rw")
				return SshAgent(object : InputStream() {
					override fun read() = pipe.read()
					override fun read(bytes: ByteArray, offset: Int, length: Int) = pipe.read(bytes, offset, length)
				}, object : OutputStream() {
					override fun write(byte: Int) = pipe.write(byte)
					override fun write(bytes: ByteArray, offset: Int, length: Int) = pipe.write(bytes, offset, length)
				}, pipe)
			}
			val channel = SocketChannel.open(StandardProtocolFamily.UNIX)
			try {
				channel.connect(UnixDomainSocketAddress.of(address ?: throw IOException("SSH_AUTH_SOCK isn't set")))
			} catch (e: Exception) {
				channel.close()
				throw e as? IOException ?: IOException(e)
			}
			return SshAgent(Channels.newInputStream(channel), Channels.newOutputStream(channel), channel)
		}
	}
}
