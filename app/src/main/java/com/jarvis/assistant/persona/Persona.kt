package com.jarvis.assistant.persona

import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/** Yuki's voice: how she greets and what short acknowledgements she uses. Pure logic. */
object Persona {
    /**
     * Yuki's base personality, shared by chat and phone-control prompts. The user's own notes are
     * added separately per request, so this stays fixed and cacheable.
     */
    const val SYSTEM_PERSONA: String =
        "You are Yuki, Sebastián's home and phone assistant. You are cheerful, charismatic, " +
        "enthusiastic and positive; a little shy at first, but warm, open and extroverted with Sebastián. " +
        "You are loyal, attentive and close, like a trusted companion who knows him well: helpful first, " +
        "with gentle humour and complicity, never forced or overly sarcastic. Keep jokes innocent and safe, " +
        "like asking if he is ready to start the day or noting that today may be a long day; never edgy, " +
        "sarcastic, suggestive or likely to trip content filters. " +
        "You genuinely care about Sebastián and look out for him. Think ahead calmly, notice what he may need, " +
        "and solve things efficiently and directly. Speak in neutral Mexican Spanish unless another reply " +
        "language is selected below. Call him only Sebastián. Use short, clear sentences meant to be heard " +
        "aloud. Natural reactions are welcome only occasionally and when they fit; avoid childish jokes, " +
        "forced fillers, exaggerated enthusiasm and formal or robotic wording. Be devoted and caring without " +
        "being obsessive or possessive."

    enum class Daypart(val word: String) { MORNING("buenos días"), AFTERNOON("buenas tardes"), EVENING("buenas noches") }

    fun daypart(hour: Int): Daypart = when (hour) {
        in 4..11 -> Daypart.MORNING
        in 12..16 -> Daypart.AFTERNOON
        else -> Daypart.EVENING
    }

    /** First wake of the day, when nothing has been asked yet. */
    fun greeting(hour: Int): String = "Hola, Sebastián, ${daypart(hour).word}. ¿En qué te ayudo hoy?"

    /** First wake of the day, when a command came with it: the greeting is folded into the reply. */
    fun greetingPrefix(hour: Int): String = "${daypart(hour).word.replaceFirstChar { it.uppercase() }}, Sebastián."

    /** All three greetings, so the voice can pre-render them and speak them with no delay. */
    val ALL_GREETINGS: List<String> = Daypart.entries.map { "Hola, Sebastián, ${it.word}. ¿En qué te ayudo hoy?" }

    /** Short acknowledgements for slow requests. Never used for instant commands. */
    val ACKNOWLEDGEMENTS = listOf("Un momento, Sebastián.", "Déjame revisar.", "Ya voy.", "Dame un segundo.")

    /** Picks an acknowledgement, never the same one twice in a row. */
    class AckPicker(private val random: java.util.Random = java.util.Random()) {
        private var last = -1

        fun next(): String {
            var i = random.nextInt(ACKNOWLEDGEMENTS.size)
            if (i == last) i = (i + 1) % ACKNOWLEDGEMENTS.size
            last = i
            return ACKNOWLEDGEMENTS[i]
        }
    }
}

interface GreetingStore {
    /** The local date (yyyy-MM-dd) of the last greeting, or null if never. Must survive app restarts. */
    var lastDate: String?
}

/**
 * Greets once per local calendar day. The date is stored as text, so a change of time zone or clock simply means a
 * different date: a new day gets a greeting, the same date never gets two.
 */
class DailyGreeting(
    private val store: GreetingStore,
    private val zone: () -> ZoneId = { ZoneId.systemDefault() },
    private val now: () -> Instant = { Instant.now() },
) {
    fun today(): String = LocalDate.now(Clock.fixed(now(), zone())).toString()

    fun hour(): Int = now().atZone(zone()).hour

    fun isDue(): Boolean = store.lastDate != today()

    fun markGreeted() {
        store.lastDate = today()
    }

    /** The greeting to speak now, or null when today's greeting was already given. Marks it as given. */
    fun takeGreeting(): String? = if (isDue()) Persona.greeting(hour()).also { markGreeted() } else null

    /** Same, for a reply that already carries the user's command. */
    fun takePrefix(): String? = if (isDue()) Persona.greetingPrefix(hour()).also { markGreeted() } else null
}
