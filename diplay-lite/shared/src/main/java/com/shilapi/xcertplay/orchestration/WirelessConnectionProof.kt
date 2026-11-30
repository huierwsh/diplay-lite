package com.shilapi.xcertplay.orchestration

internal class ControlProof<S : Any> {
    private var generation = -1
    private var session: S? = null
    private var authenticated = false

    @Synchronized
    fun begin(generation: Int) {
        clear()
        this.generation = generation
    }

    @Synchronized
    fun activate(generation: Int, session: S) {
        if (this.generation != generation || this.session === session) return
        this.session = session
        authenticated = false
    }

    @Synchronized
    fun authenticated(generation: Int) {
        if (this.generation != generation || session == null) return
        authenticated = true
    }

    @Synchronized
    fun hasAuthenticatedControl(generation: Int): Boolean =
        this.generation == generation && session != null && authenticated

    @Synchronized
    fun end(generation: Int, session: S) {
        if (this.generation != generation || this.session !== session) return
        this.session = null
        authenticated = false
    }

    @Synchronized
    fun clear() {
        generation = -1
        session = null
        authenticated = false
    }
}

internal class MediaProof<S : Any> {
    private var generation = -1
    private var session: S? = null
    private var rendered = false
    private var confirmation: (() -> Unit)? = null

    @Synchronized
    fun begin(generation: Int, confirmation: () -> Unit) {
        clear()
        this.generation = generation
        this.confirmation = confirmation
    }

    @Synchronized
    fun activate(generation: Int, session: S) {
        if (this.generation != generation || this.session === session) return
        this.session = session
        rendered = false
    }

    @Synchronized
    fun rendered(generation: Int, session: S) {
        if (this.generation != generation || this.session !== session) return
        rendered = true
    }

    @Synchronized
    fun hasRenderedFrame(generation: Int): Boolean =
        this.generation == generation && session != null && rendered

    @Synchronized
    fun confirm(generation: Int) {
        if (this.generation != generation || session == null || !rendered) return
        val callback = confirmation ?: return
        confirmation = null
        callback()
    }

    @Synchronized
    fun end(generation: Int, session: S) {
        if (this.generation != generation || this.session !== session) return
        this.session = null
        rendered = false
    }

    @Synchronized
    fun clear() {
        generation = -1
        session = null
        rendered = false
        confirmation = null
    }
}
