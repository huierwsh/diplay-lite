package com.shilapi.xcertplay.diag

object CarPlayStageLog {
    @Volatile
    private var sink: ((stage: String, detail: String) -> Unit)? = null

    @Volatile
    private var failureSink: ((stage: String, failureClass: String, detail: String) -> Unit)? = null

    @Volatile
    private var credentialSink: ((beforeAirPlayTcp: Boolean) -> Unit)? = null

    @Volatile
    private var tcpAcceptedSink: (() -> Unit)? = null

    @Volatile
    private var credentialNoAuthSink: (() -> Unit)? = null

    fun install(sink: ((stage: String, detail: String) -> Unit)?) {
        this.sink = sink
    }

    fun installFailure(sink: ((stage: String, failureClass: String, detail: String) -> Unit)?) {
        this.failureSink = sink
    }

    fun installCredential(
        credential: ((beforeAirPlayTcp: Boolean) -> Unit)?,
        tcpAccepted: (() -> Unit)?,
        noAuth: (() -> Unit)? = null,
    ) {
        credentialSink = credential
        tcpAcceptedSink = tcpAccepted
        credentialNoAuthSink = noAuth
    }

    fun credentialNoAuth() {
        credentialNoAuthSink?.invoke()
    }

    fun credentialIssued(beforeAirPlayTcp: Boolean) {
        credentialSink?.invoke(beforeAirPlayTcp)
    }

    fun airPlayTcpAccepted() {
        tcpAcceptedSink?.invoke()
    }

    fun stage(stage: String, detail: String) {
        sink?.invoke(stage, detail)
    }

    fun failure(stage: String, failureClass: String, detail: String) {
        failureSink?.invoke(stage, failureClass, detail)
    }
}
