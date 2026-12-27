package pt.tiago.blocknight.agentapi

import android.app.Activity
import android.app.Application
import android.app.Service
import android.content.ComponentName
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.RemoteException
import android.view.WindowManager
import pt.tiago.blocknight.core.model.Command
import pt.tiago.blocknight.core.model.GameState
import pt.tiago.blocknight.core.model.PieceType
import pt.tiago.blocknight.core.random.BagRandomizer
import pt.tiago.blocknight.core.rules.Engine
import pt.tiago.blocknight.core.rules.MatchRule
import pt.tiago.blocknight.game.GameSession
import java.lang.ref.WeakReference

/**
 * Agent API (blocknight-agent mod, not part of upstream Block Night).
 *
 * A bound service, protected by a signature permission, through which an agent app on the same phone gets
 * the running game's state each time a piece spawns or the game's phase changes, and sends commands. The
 * commands go through [GameSession.command], the same path the on-screen buttons use, so the game's rules,
 * timing and UI are unchanged. Everything runs on the main thread, where the game's frame loop runs.
 *
 * Messages (android.os.Messenger):
 * - client -> game: [MSG_REGISTER] (replyTo = the client's Messenger), [MSG_COMMANDS] (data "commands":
 *   String[] of [Command] names, applied in order within the next tick, plus "seq": the state seq they answer).
 *   In a Player vs Adversary match also [MSG_PICK] (data "position": the state's "openPick", "shape": a piece's
 *   name), which deals that piece into Next. A pick for a position that is not open is dropped.
 * - game -> client: [MSG_STATE] with [stateBundle].
 */
class AgentApiService : Service() {
    private val messenger = Messenger(Handler(Looper.getMainLooper()) { msg -> handle(msg); true })

    override fun onBind(intent: Intent?): IBinder {
        trackActivities(application)
        return messenger.binder
    }

    override fun onUnbind(intent: Intent?): Boolean {
        client = null
        unlinkAgent()
        updateScreenOn(false)
        return false
    }

    // An agent that runs in the background is scheduled as background work: on Samsung it gets the small
    // cores only, and throttling slows those most. Binding to the agent's link service (if it has one) marks
    // it as working for the app on screen, so Android schedules it with the game.
    private var link: ServiceConnection? = null

    private fun linkAgent(uid: Int) {
        unlinkAgent()
        val pkg = packageManager.getPackagesForUid(uid)?.firstOrNull() ?: return
        val conn = object : ServiceConnection {
            override fun onServiceConnected(n: ComponentName?, b: IBinder?) {}
            override fun onServiceDisconnected(n: ComponentName?) {}
        }
        val ok = try {
            bindService(Intent(ACTION_AGENT_LINK).setPackage(pkg), conn, BIND_AUTO_CREATE or BIND_IMPORTANT)
        } catch (_: SecurityException) { false }
        if (ok) link = conn else try { unbindService(conn) } catch (_: Exception) {}
    }

    private fun unlinkAgent() {
        link?.let { try { unbindService(it) } catch (_: Exception) {} }
        link = null
    }

    override fun onDestroy() { unlinkAgent(); super.onDestroy() }

    private fun handle(msg: Message) {
        when (msg.what) {
            MSG_PICK -> {
                val shape = msg.data.getString("shape")
                val type = PieceType.TETROMINOES.firstOrNull { it.name == shape } ?: return
                session?.get()?.pick(msg.data.getInt("position", -1), type)
            }
            MSG_REGISTER -> { client = msg.replyTo; lastSent = null; linkAgent(msg.sendingUid); publishNow() }
            MSG_COMMANDS -> {
                val s = session?.get() ?: return
                val seq = msg.data.getLong("seq", -1)
                if (seq != -1L && seq != currentSeq()) return  // an answer to an old state: the piece has moved on
                // Timing for the agent's log: how long the answer took and how far the piece fell meanwhile.
                rxAt = android.os.SystemClock.uptimeMillis()
                rxMs = rxAt - pubMs
                rxTicks = s.state.ticks - pubTicks
                rxY = s.state.active?.y ?: Int.MIN_VALUE
                answeredY = pubY
                for (name in msg.data.getStringArray("commands") ?: return) {
                    val c = Command.entries.firstOrNull { it.name == name } ?: continue
                    s.command(c)
                }
            }
        }
    }

    companion object {
        const val MSG_REGISTER = 1
        const val MSG_COMMANDS = 2
        const val MSG_STATE = 3
        const val MSG_PICK = 4
        /** An agent's optional service for [linkAgent]: bound while the agent is connected. */
        const val ACTION_AGENT_LINK = "pt.tiago.blocknight.api.AGENT_LINK"

        private var session: WeakReference<GameSession>? = null
        private var client: Messenger? = null
        private var lastSent: Any? = null
        private var seq = 0L
        fun currentSeq() = seq

        // Timing (sent with each state, about the previous answer): when and where the last piece was
        // published, and where it was when the agent's commands arrived. frameMs: recent frame interval.
        private var pubMs = 0L
        private var pubTicks = 0L
        private var pubY = Int.MIN_VALUE
        private var answeredY = Int.MIN_VALUE
        private var rxMs = -1L
        private var rxAt = 0L
        private var rxTicks = -1L
        private var rxY = Int.MIN_VALUE
        private var lastFrameMs = 0L
        private var frameMs = 0.0

        // Moves sent through this API are not touches, so the screen timeout would turn the screen off (and pause
        // the game) while the agent plays. Keep the game's window on while an agent is connected and a game runs.
        // (The agent app's own screen wake lock is cut off by Samsung's wake-lock abuse check after a few minutes.)
        private var tracking = false
        private var resumed: WeakReference<Activity>? = null
        private var screenOn = false

        private fun trackActivities(app: Application) {
            if (tracking) return
            tracking = true
            app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
                override fun onActivityResumed(a: Activity) { resumed = WeakReference(a); applyScreenOn() }
                override fun onActivityPaused(a: Activity) {}
                override fun onActivityCreated(a: Activity, b: Bundle?) {}
                override fun onActivityStarted(a: Activity) {}
                override fun onActivityStopped(a: Activity) {}
                override fun onActivitySaveInstanceState(a: Activity, b: Bundle) {}
                override fun onActivityDestroyed(a: Activity) {}
            })
        }

        private fun updateScreenOn(on: Boolean) {
            if (on == screenOn) return
            screenOn = on
            applyScreenOn()
        }

        private fun applyScreenOn() {
            val w = resumed?.get()?.window ?: return
            if (screenOn) w.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            else w.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }

        /** Called by every new GameSession. */
        fun attach(s: GameSession) { session = WeakReference(s); lastSent = null }

        /** Called on the main thread after each frame: publish when a piece spawned or the phase changed. */
        fun afterFrame(s: GameSession) {
            if (client == null || session?.get() !== s) return
            val now = android.os.SystemClock.uptimeMillis()
            if (lastFrameMs != 0L) frameMs = if (frameMs == 0.0) (now - lastFrameMs).toDouble() else frameMs * 0.9 + (now - lastFrameMs) * 0.1
            lastFrameMs = now
            updateScreenOn(s.phase == GameSession.Phase.PLAYING || s.phase == GameSession.Phase.COUNTDOWN)
            // Once per piece (not on every row it falls) and on every phase change.
            val key = Triple(s.phase, s.state.active == null, s.state.pieces)
            if (key == lastSent) return
            lastSent = key
            publish(s)
        }

        private fun publishNow() { session?.get()?.let { lastSent = Triple(it.phase, it.state.active == null, it.state.pieces); publish(it) } }

        private fun publish(s: GameSession) {
            val c = client ?: return
            seq++
            pubMs = android.os.SystemClock.uptimeMillis()
            pubTicks = s.state.ticks
            pubY = s.state.active?.y ?: Int.MIN_VALUE
            val msg = Message.obtain(null, MSG_STATE)
            msg.data = stateBundle(s.state, s.phase, seq)
            try { c.send(msg) } catch (_: RemoteException) { client = null; updateScreenOn(false) }
        }

        /** The pieces after the active one. In a match, only those already dealt. */
        private fun nextPieces(st: GameState): Array<String> =
            Array(st.match?.queue?.size ?: st.rules.previewCount) { Engine.previewAt(st, it).name }

        fun stateBundle(st: GameState, phase: GameSession.Phase, seq: Long): Bundle = Bundle().apply {
            putLong("seq", seq)
            putString("phase", phase.name)
            putString("mode", st.rules.mode.name)
            putInt("speed", st.level)
            putIntArray("board", st.board.toIntArray())  // width x height, row-major from the bottom, 0 = empty, 1..7 = pieces
            // 10 x 40 (20 visible) except Marquee Board, 20 x 80 (40 visible), whose small pieces are 11..15.
            putInt("width", st.board.width)
            putInt("height", st.board.height)
            putInt("visible", st.board.visible)
            st.active?.let { putString("active", it.type.name); putIntArray("activePos", intArrayOf(it.rot, it.x, it.y)) }
            st.hold?.let { putString("hold", it.name) }
            putBoolean("holdUsed", st.holdUsed)
            putStringArray("next", nextPieces(st))
            st.match?.let { m ->
                val r = st.rules.match!!
                val h = m.history
                putInt("cap", r.cap)
                putDouble("limit", r.limit)
                putInt("openPick", Engine.openPick(st) ?: -1)
                putIntArray("picks", h.picks.toIntArray())  // the counted picks, oldest first, shapes 0..6
                putIntArray("since", h.since.toIntArray())
                putInt("run", h.run)
                putInt("penaltyLeft", h.penaltyLeft)
                putBooleanArray("wouldTrigger", MatchRule.wouldTrigger(h, r.limit))
                putInt("penalties", m.penalties)
                putInt("fallbacks", m.fallbacks)
                // While Hold is empty: the bag piece that fills Next if the Player makes its first hold.
                if (st.hold == null) putString("filler", BagRandomizer.pieceAt(st.rules, st.nextIndex + if (st.active == null) 2 else 1).name)
            }
            putInt("pieces", st.pieces)
            putInt("lines", st.lines)
            putInt("zenClears", st.zenClears)
            putBoolean("b2b", st.backToBack)
            putInt("combo", st.combo)
            putLong("ticks", st.ticks)
            putString("outcome", st.outcome?.toString())
            putDouble("frameMs", frameMs)
            putLong("publishedAt", pubMs)  // SystemClock.uptimeMillis, the same clock in every app
            if (rxMs >= 0) {
                putLong("lastAnswerMs", rxMs)        // publish -> commands received, wall time
                putLong("lastAnswerAt", rxAt)
                putLong("lastAnswerTicks", rxTicks)  // the same, in game ticks (60 Hz)
                putInt("lastPublishedY", answeredY)  // the piece's row when published, and when the answer came
                putInt("lastAnsweredY", rxY)
            }
        }
    }
}
