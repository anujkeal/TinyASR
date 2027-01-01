package com.tinyasr.flow.engine

object FlowProcessor {
    private val CASUAL_PACKAGES = setOf(
        "com.whatsapp",
        "org.telegram.messenger",
        "org.thunderdog.challegram",
        "com.instagram.android",
        "com.discord",
        "com.snapchat.android",
        "com.facebook.orca",
        "com.google.android.apps.messaging",
        "com.twitter.android"
    )

    private val FORMAL_PACKAGES = setOf(
        "com.google.android.gm",
        "com.microsoft.office.outlook",
        "com.Slack",
        "notion.id",
        "com.google.android.apps.docs.editors.docs",
        "com.microsoft.office.word",
        "com.linkedin.android"
    )

    private val FILLER_REGEX = Regex(
        """(?i)(?:^|\s)(?:um+|uh+|uhm+|erm+|er+|ah+|hmm+|you know|sort of|kind of)(?=[,\s.!?;:]|$)"""
    )
    private val STUTTER_REGEX = Regex("""(?i)\b([a-z]{1,12})\s+\1\b""")

    fun resolveTone(configured: FlowTone, targetPackage: String?): FlowTone {
        if (configured != FlowTone.AUTO) return configured
        if (targetPackage == null) return FlowTone.CLEAN
        return when {
            targetPackage in CASUAL_PACKAGES -> FlowTone.CASUAL
            targetPackage in FORMAL_PACKAGES -> FlowTone.FORMAL
            else -> FlowTone.CLEAN
        }
    }

    fun process(
        rawText: String,
        prefs: FlowPreferences,
        targetPackage: String? = null
    ): String {
        val trimmed = rawText.trim()
        if (trimmed.isEmpty()) return ""

        val effectiveTone = resolveTone(prefs.tone, targetPackage)
        if (effectiveTone == FlowTone.RAW) return trimmed

        var text = trimmed

        // 1. Voice Snippets expansion (check full-utterance or "insert <trigger>" first)
        val snippets = prefs.getSnippets()
        val lowerNormalized = text.lowercase().replace(Regex("[.,!?]+$"), "").trim()
        for (snippet in snippets) {
            val trig = snippet.trigger.trim().lowercase()
            if (trig.isNotEmpty() && (lowerNormalized == trig || lowerNormalized == "insert $trig")) {
                return snippet.expansion
            }
        }

        // 2. Spoken formatting commands
        if (prefs.spokenFormatting) {
            text = applySpokenFormatting(text)
        }

        // 3. Filler word & stutter removal
        if (prefs.removeFillers) {
            text = removeFillersAndStutters(text)
        }

        // 4. Real-time self-corrections
        if (prefs.selfCorrections) {
            text = applySelfCorrections(text)
        }

        // 5. Personal Dictionary replacements
        text = applyPersonalDictionary(text, prefs.getDictionary())

        // 6. Tone & punctuation polish
        text = applyTonePolish(text, effectiveTone)

        return text.trim()
    }

    private fun applySpokenFormatting(input: String): String {
        var s = input
        s = s.replace(Regex("""(?i)\s*\bnew paragraph\b[.,]?\s*"""), "\n\n")
        s = s.replace(Regex("""(?i)\s*\b(new line|next line)\b[.,]?\s*"""), "\n")
        s = s.replace(Regex("""(?i)\s*\bbullet point\b[.,]?\s*"""), "\n• ")
        s = s.replace(Regex("""(?i)\s+\bcomma\b[.,]?"""), ",")
        s = s.replace(Regex("""(?i)\s+\b(period|full stop)\b[.,]?"""), ".")
        s = s.replace(Regex("""(?i)\s+\bquestion mark\b[.,]?"""), "?")
        s = s.replace(Regex("""(?i)\s+\bexclamation (mark|point)\b[.,]?"""), "!")

        // Format inline numbered lists: "1. Apples 2. Bananas" -> "\n1. Apples\n2. Bananas"
        s = s.replace(Regex("""(?<!^)(?<!\n)\s+(\d{1,2}\.\s+)"""), "\n$1")
        return s
    }

    private fun removeFillersAndStutters(input: String): String {
        var s = input
        // Remove standalone fillers
        s = FILLER_REGEX.replace(s, " ")
        // Remove immediate repeated stutter words ("I I want" -> "I want")
        s = STUTTER_REGEX.replace(s, "$1")
        // Clean up orphaned commas left by filler removal (", ," or "^, ")
        s = s.replace(Regex("""\s*,\s*,+"""), ",")
        s = s.replace(Regex("""^[,\s]+"""), "")
        s = s.replace(Regex("""[ \t]{2,}"""), " ")
        return s
    }

    private fun applySelfCorrections(input: String): String {
        var s = input

        // "scratch that" / "never mind" -> drop the preceding clause
        s = s.replace(
            Regex("""(?i)[^.!?\n]*\b(scratch that|never mind|forget that)\b[.,!?\s]*"""),
            ""
        )

        // Mid-sentence replacement: "... actually make it X" / "... I mean X" / "... no wait X" / "... sorry I meant X"
        val correctionCue = Regex(
            """(?i)\b(?:actually[,\s]+make it|actually[,\s]+no|no[,\s]+wait|sorry[,\s]+i meant|i mean|correction)\b[:,]?\s+"""
        )

        val lines = s.split("\n").map { line ->
            var current = line
            val match = correctionCue.find(current)
            if (match != null) {
                val before = current.substring(0, match.range.first).trim()
                val after = current.substring(match.range.last + 1).trim()
                if (after.isNotEmpty()) {
                    // Find last sentence/clause boundary in `before`
                    val lastBoundary = maxOf(
                        before.lastIndexOf('.'),
                        before.lastIndexOf('!'),
                        before.lastIndexOf('?'),
                        before.lastIndexOf(',')
                    )
                    current = if (lastBoundary >= 0) {
                        val prefix = before.substring(0, lastBoundary + 1).trim()
                        if (prefix.isEmpty()) after else "$prefix $after"
                    } else {
                        // If correcting a time/number/short phrase at the end of a clause, keep leading context if > 4 words
                        val beforeWords = before.split(Regex("\\s+"))
                        val afterWords = after.split(Regex("\\s+"))
                        if (beforeWords.size > 4 && afterWords.size <= 3) {
                            beforeWords.dropLast(afterWords.size).joinToString(" ") + " " + after
                        } else {
                            after
                        }
                    }
                }
            }
            current
        }
        return lines.joinToString("\n")
    }

    private fun applyPersonalDictionary(input: String, entries: List<DictionaryEntry>): String {
        var s = input
        for (entry in entries) {
            val target = entry.word.trim()
            if (target.isEmpty()) continue

            val spoken = entry.spokenAs.trim()
            if (spoken.isNotEmpty()) {
                val spokenRegex = Regex("""(?i)\b${Regex.escape(spoken)}\b""")
                s = spokenRegex.replace(s, Regex.escapeReplacement(target))
            }
            val exactRegex = Regex("""(?i)\b${Regex.escape(target)}\b""")
            s = exactRegex.replace(s, Regex.escapeReplacement(target))
        }
        return s
    }

    private fun applyTonePolish(input: String, tone: FlowTone): String {
        var s = input
            .replace(Regex("""[ \t]+([.,!?;:])"""), "$1")
            .replace(Regex("""[ \t]{2,}"""), " ")
            .replace(Regex("""\n{3,}"""), "\n\n")
            .trim()

        if (s.isEmpty()) return s

        // Capitalize first letter of text and after sentence endings
        s = s.replaceFirstChar { if (it.isLowerCase()) it.titlecase() else it.toString() }
        s = Regex("""([.!?]\s+|\n)([a-z])""").replace(s) { m ->
            m.groupValues[1] + m.groupValues[2].uppercase()
        }

        when (tone) {
            FlowTone.CASUAL -> {
                // Wispr Flow casual chat style: strip trailing single period on short messages
                if (!s.contains('\n') && s.count { it == '.' } == 1 && s.endsWith(".")) {
                    s = s.dropLast(1)
                }
            }
            FlowTone.FORMAL -> {
                if (!s.endsWith(".") && !s.endsWith("!") && !s.endsWith("?") && !s.endsWith(":")) {
                    s = "$s."
                }
            }
            else -> Unit
        }
        return s
    }
}
