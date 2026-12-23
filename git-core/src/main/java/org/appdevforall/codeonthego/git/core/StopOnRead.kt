package org.appdevforall.codeonthego.git.core

import org.eclipse.jgit.api.TransportConfigCallback
import org.eclipse.jgit.transport.Transport
import org.eclipse.jgit.transport.TransportHttp
import org.eclipse.jgit.transport.http.HttpConnection
import org.eclipse.jgit.transport.http.HttpConnectionFactory
import org.eclipse.jgit.transport.http.HttpConnectionFactory2
import java.io.FilterInputStream
import java.io.InputStream
import java.io.InterruptedIOException
import java.net.Proxy
import java.net.URL

/**
 * Stops an HTTP transfer at its next read once [stopped] says so. JGit asks a ProgressMonitor whether
 * to cancel only between objects, so without this a large object, or a pack served whole over dumb
 * HTTP, keeps downloading to its end after a stop (ADFA-6510: Instant Wipe stops a clone outside the
 * projects folder, and what it writes must go at once).
 */
internal class StopOnRead(
	private val stopped: () -> Boolean,
) : TransportConfigCallback {
	override fun configure(transport: Transport) {
		if (transport is TransportHttp) transport.httpConnectionFactory = Factory(transport.httpConnectionFactory, stopped)
	}

	private class Factory(
		private val factory: HttpConnectionFactory,
		private val stopped: () -> Boolean,
	) : HttpConnectionFactory2 {
		override fun create(url: URL): HttpConnection = Connection(factory.create(url), stopped)

		override fun create(
			url: URL,
			proxy: Proxy,
		): HttpConnection = Connection(factory.create(url, proxy), stopped)

		// JGit's own session sets up TLS on its own connection type in place, so it gets the one inside.
		override fun newSession(): HttpConnectionFactory2.GitSession? =
			(factory as? HttpConnectionFactory2)?.newSession()?.let { session ->
				object : HttpConnectionFactory2.GitSession {
					override fun configure(
						connection: HttpConnection,
						sslVerify: Boolean,
					): HttpConnection = Connection(session.configure((connection as? Connection)?.inner ?: connection, sslVerify), stopped)

					override fun close() = session.close()
				}
			}
	}

	internal class Connection(
		val inner: HttpConnection,
		private val stopped: () -> Boolean,
	) : HttpConnection by inner {
		override fun getInputStream(): InputStream = Stream(inner.inputStream, stopped)
	}

	internal class Stream(
		stream: InputStream,
		private val stopped: () -> Boolean,
	) : FilterInputStream(stream) {
		override fun read(): Int {
			check()
			return super.read()
		}

		override fun read(
			b: ByteArray,
			off: Int,
			len: Int,
		): Int {
			check()
			return super.read(b, off, len)
		}

		override fun skip(n: Long): Long {
			check()
			return super.skip(n)
		}

		private fun check() {
			if (stopped()) throw InterruptedIOException("Clone stopped")
		}
	}
}
