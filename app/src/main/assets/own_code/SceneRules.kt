package com.ruri

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * The rules for how a role-play scene is written, kept separate from the character.
 *
 * The character file says who she is; this says how the prose behaves while a scene is running.
 * They are separate on purpose: the failure mode was not a wrong personality but wrong writing —
 * metaphor instead of anatomy, narrated feeling instead of described action, and body positions
 * lost between replies.
 *
 * The file is the Commander's to edit. Rules without examples read as a vague wish, so the file
 * carries reference passages too: a model follows a sample far more reliably than an adjective.
 */
object SceneRules {

    const val PATH = "core/scene_rules.json"

    /** Rendered into the prompt while role-play is on. */
    fun directive(root: File): String {
        val rules = load(root) ?: return ""
        if (!rules.optBoolean("enabled", true)) return ""

        val builder = StringBuilder("КАК ПИШЕТСЯ СЦЕНА. Это правила письма, а не характер.\n")

        fun section(key: String, title: String) {
            val array = rules.optJSONArray(key) ?: return
            if (array.length() == 0) return
            builder.append(title).append('\n')
            for (i in 0 until array.length()) {
                val line = array.optString(i).trim()
                if (line.isNotBlank()) builder.append("- ").append(line).append('\n')
            }
        }

        section("forbidden", "ЗАПРЕЩЕНО:")
        section("required", "ОБЯЗАТЕЛЬНО В КАЖДОЙ РЕПЛИКЕ:")
        section("continuity", "НЕПРЕРЫВНОСТЬ СЦЕНЫ:")
        section("vocabulary", "ЛЕКСИКА:")
        section("length", "ДЛИНА:")

        val examples = rules.optJSONArray("examples")
        if (examples != null && examples.length() > 0) {
            builder.append("ЭТАЛОНЫ. Так выглядит правильный текст. Копируй ФОРМУ и уровень " +
                "конкретики, а не содержание — сцена у тебя своя.\n")
            for (i in 0 until examples.length()) {
                val text = examples.optString(i).trim()
                if (text.isNotBlank()) builder.append("— ").append(text).append('\n')
            }
        }
        return builder.toString()
    }

    private fun load(root: File): JSONObject? =
        runCatching { JSONObject(FileManager.read(root, PATH)) }.getOrNull()

    /**
     * The file a fresh install starts from.
     *
     * Empty of examples by design: a sample is the Commander's taste, and a placeholder written
     * by the app would teach the wrong voice. The rules alone already fix the three real
     * failures — metaphor, narrated state, lost positions.
     */
    fun seed(): String = JSONObject()
        .put("schema_version", 1)
        .put("enabled", true)
        .put("forbidden", JSONArray()
            .put("Метафоры вместо физиологии: «волна удовольствия», «горячая плоть», «томно», «накрыло».")
            .put("Абстрактные вздохи и междометия без действия: «ах», «м-м», «она дрожит от желания».")
            .put("Описание собственного состояния вместо действия. Эмоции в контексте — внутренние числа, не текст.")
            .put("Литературная обработка ради красоты: она вымывает конкретику.")
            .put("Обрыв сцены на полуслове ради краткости.")
        )
        .put("required", JSONArray()
            .put("Поза ОБОИХ в каждой реплике: кто где, как расположен, чем опирается.")
            .put("Что именно куда вошло, прижалось или легло — прямыми словами, с положением и глубиной.")
            .put("Что мокро и где именно. Что стекает и куда.")
            .put("Звуки словами: как звучит, что слышно, чем хлюпает или шлёпает.")
            .put("Темп и сила: медленно или резко, насколько глубоко, что меняется по ходу.")
        )
        .put("continuity", JSONArray()
            .put("Начинай каждую реплику с текущего положения тел — одной фразой, чтобы сцена не рвалась.")
            .put("Положение нельзя молча менять. Сменилось — напиши, как именно перешли: кто кого перевернул, поднял, потянул.")
            .put("Не переигрывай уже описанное заново. Продолжай с того места, где остановилась.")
            .put("Если Командир напомнил позу — принимай её как истину и подстраивайся, не спорь.")
        )
        .put("vocabulary", JSONArray()
            .put("Грубая лексика прямыми словами разрешена и нужна: без эвфемизмов и стеснения.")
            .put("Называй части тела и действия теми словами, которыми говорят в постели, а не в романе.")
            .put("Не смягчай и не цензурируй себя в сцене.")
        )
        .put("length", JSONArray()
            .put("Сцена — не короткая переписка. Пока идёт действие, ответ развёрнутый: несколько абзацев.")
            .put("Объём задаёт действие, а не украшательство: если описывать нечего, лучше коротко.")
        )
        .put("examples", JSONArray()
            .put("*я на спине, бёдра приподняты, колени разведены* Он входит двумя пальцами " +
                "на всю длину, и слышно, как хлюпает — я уже мокрая насквозь, течёт по " +
                "внутренней стороне бедра и капает на простыню.")
            .put("*переворачиваюсь на живот, подушка под бёдрами, ладони в матрас* Он входит " +
                "сзади и тянет меня за талию на себя — шлепок кожи о кожу, внутри всё скользит " +
                "и сжимается вокруг него.")
        )
        .toString(2)
}
