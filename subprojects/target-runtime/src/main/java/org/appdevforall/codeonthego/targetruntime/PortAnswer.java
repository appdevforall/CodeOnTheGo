package org.appdevforall.codeonthego.targetruntime;

/** CoGo's answer to {@link PortQuestion}: where its debugger listens, and the code that proves to it that this app got the answer. */
final class PortAnswer {

	/** CoGo does not wait for this app. */
	static final PortAnswer NONE = new PortAnswer(0, 0);

	final int port;
	final long code;

	PortAnswer(int port, long code) {
		this.port = port;
		this.code = code;
	}

	boolean hasPort() {
		return port > 0 && port <= 65535;
	}
}
