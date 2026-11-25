package com.droidamp.player.audio.audiophile

import com.droidamp.player.audio.dsp.BiquadFilter
import com.droidamp.player.audio.dsp.BiquadFilterType
import java.util.Locale
import kotlin.math.ceil
import kotlin.math.exp
import kotlin.math.ln

/**
 * Pure-Kotlin EqualizerAPO / AutoEQ / Oratory1990 / Squig.link `.txt` profile codec.
 *
 * Parses offline presets such as:
 * ```
 * Preamp: -6.2 dB
 * Filter 1: ON LSC Fc 105 Hz Gain 5.5 dB Q 0.71
 * Filter 2: ON PK Fc 2400 Hz Gain -3.1 dB Q 2.10
 * ```
 * and automatically computes peak-safe negative headroom [computeAutoHeadroomPreampDb] when
 * `Preamp:` is omitted or leaves positive peak gain across `20 Hz..20 kHz`.
 */
object AutoEqTxtCodec {
  private val PREAMP_REGEX =
    Regex("""^preamp\s*:\s*([+-]?\d+(?:[.,]\d+)?)\s*(?:db)?""", RegexOption.IGNORE_CASE)

  private val FILTER_HEADER_REGEX =
    Regex("""^filter(?:\s+\d+)?\s*:\s*(.+)$""", RegexOption.IGNORE_CASE)

  private val FC_REGEX =
    Regex("""\bfc\s+([+-]?\d+(?:[.,]\d+)?)(?:\s*hz)?\b""", RegexOption.IGNORE_CASE)

  private val GAIN_REGEX =
    Regex("""\bgain\s+([+-]?\d+(?:[.,]\d+)?)(?:\s*db)?\b""", RegexOption.IGNORE_CASE)

  private val Q_REGEX =
    Regex("""\bq\s+([+-]?\d+(?:[.,]\d+)?)\b""", RegexOption.IGNORE_CASE)

  private val NON_ALNUM_REGEX = Regex("[^a-z0-9]+")

  private const val HEADROOM_SWEEP_BINS = 200
  private val HEADROOM_SWEEP_FREQS_HZ =
    DoubleArray(HEADROOM_SWEEP_BINS + 1) { i ->
      val lnMin = ln(20.0)
      val lnMax = ln(20_000.0)
      exp(lnMin + (lnMax - lnMin) * (i.toDouble() / HEADROOM_SWEEP_BINS.toDouble()))
    }

  private val TYPE_TOKENS =
    mapOf(
      "PK" to BiquadFilterType.PEAKING,
      "PEQ" to BiquadFilterType.PEAKING,
      "LS" to BiquadFilterType.LOW_SHELF,
      "LSC" to BiquadFilterType.LOW_SHELF,
      "LSQ" to BiquadFilterType.LOW_SHELF,
      "HS" to BiquadFilterType.HIGH_SHELF,
      "HSC" to BiquadFilterType.HIGH_SHELF,
      "HSQ" to BiquadFilterType.HIGH_SHELF,
      "LP" to BiquadFilterType.LOW_PASS,
      "LPQ" to BiquadFilterType.LOW_PASS,
      "HP" to BiquadFilterType.HIGH_PASS,
      "HPQ" to BiquadFilterType.HIGH_PASS,
      "NO" to BiquadFilterType.NOTCH,
      "AP" to BiquadFilterType.ALL_PASS,
    )

  fun looksLikeAutoEqTxt(sampleText: String): Boolean {
    var hasFilterLine = false
    for (rawLine in sampleText.lineSequence().take(64)) {
      val line = rawLine.removePrefix("\uFEFF").trim()
      if (line.isEmpty() || line.startsWith('#') || line.startsWith(';')) continue
      val match = FILTER_HEADER_REGEX.matchEntire(line) ?: continue
      val body = match.groupValues[1]
      if (FC_REGEX.containsMatchIn(body)) {
        hasFilterLine = true
        break
      }
    }
    return hasFilterLine
  }

  fun parse(
    text: String,
    profileName: String,
    profileId: String = generateProfileId(profileName),
  ): PeqProfile? {
    var parsedPreampDb: Float? = null
    val bands = ArrayList<PeqBand>()

    for (rawLine in text.lineSequence()) {
      val clean = rawLine.removePrefix("\uFEFF").trim()
      if (clean.isEmpty() || clean.startsWith('#') || clean.startsWith(';')) continue

      PREAMP_REGEX.matchEntire(clean)?.let { preampMatch ->
        parseFloatDecimal(preampMatch.groupValues[1])?.let { parsedPreampDb = it }
        continue
      }

      val filterMatch = FILTER_HEADER_REGEX.matchEntire(clean) ?: continue
      if (bands.size >= PeqProfile.MAX_BANDS) continue
      parseFilterBody(filterMatch.groupValues[1])?.let { bands.add(it) }
    }

    if (bands.isEmpty()) return null

    val safeAutoPreamp = computeAutoHeadroomPreampDb(bands)
    val resolvedPreamp = parsedPreampDb?.let { minOf(it, safeAutoPreamp) } ?: safeAutoPreamp

    return PeqProfile(
      id = profileId,
      name = profileName.trim().ifEmpty { "AutoEQ Import" },
      preampDb = resolvedPreamp,
      bands = bands,
    ).sanitized()
  }

  fun encode(profile: PeqProfile): String {
    val safe = profile.sanitized()
    return buildString {
      append("Preamp: ")
      append(String.format(Locale.US, "%.1f dB", safe.preampDb))
      append('\n')
      safe.bands.forEachIndexed { idx, band ->
        val stateWord = if (band.enabled) "ON" else "OFF"
        val typeCode =
          when (band.type) {
            BiquadFilterType.PEAKING -> "PK"
            BiquadFilterType.LOW_SHELF -> "LSC"
            BiquadFilterType.HIGH_SHELF -> "HSC"
            BiquadFilterType.LOW_PASS -> "LPQ"
            BiquadFilterType.HIGH_PASS -> "HPQ"
            BiquadFilterType.NOTCH -> "NO"
            BiquadFilterType.ALL_PASS -> "AP"
          }
        append("Filter ").append(idx + 1).append(": ")
          .append(stateWord).append(' ')
          .append(typeCode).append(" Fc ")
          .append(String.format(Locale.US, "%.1f Hz", band.frequencyHz))
        if (band.type == BiquadFilterType.PEAKING ||
          band.type == BiquadFilterType.LOW_SHELF ||
          band.type == BiquadFilterType.HIGH_SHELF
        ) {
          append(" Gain ").append(String.format(Locale.US, "%.1f dB", band.gainDb))
        }
        append(" Q ").append(String.format(Locale.US, "%.2f", band.q))
        append('\n')
      }
    }
  }

  /**
   * Analytically sweeps the cascaded EQ magnitude curve from 20 Hz to 20 kHz and returns
   * a safe non-positive headroom preamp (`<= 0.0 dB`, quantized to 0.1 dB) so positive filter
   * peaks never drive the internal mix above 0 dBFS.
   */
  fun computeAutoHeadroomPreampDb(
    bands: List<PeqBand>,
    sampleRateHz: Int = 44_100,
  ): Float {
    val active = bands.filter { it.enabled }
    if (active.isEmpty()) return 0f

    val designCoeffs =
      active.map { band ->
        BiquadFilter.design(
          type = band.type,
          sampleRateHz = sampleRateHz,
          centerFreqHz = band.frequencyHz,
          gainDb = band.gainDb,
          q = band.q,
          maxGainDb = PeqBand.MAX_GAIN_DB,
        )
      }

    var maxPeakDb = 0.0
    for (i in HEADROOM_SWEEP_FREQS_HZ.indices) {
      val f = HEADROOM_SWEEP_FREQS_HZ[i]
      var sumDb = 0.0
      for (c in designCoeffs) {
        sumDb += BiquadFilter.magnitudeDbAt(c, f, sampleRateHz)
      }
      if (sumDb > maxPeakDb) maxPeakDb = sumDb
    }

    if (maxPeakDb <= 0.05) return 0f
    val tenths = ceil(maxPeakDb * 10.0) / 10.0
    return (-tenths).toFloat().coerceIn(PeqProfile.MIN_PREAMP_DB, 0f)
  }

  private fun parseFilterBody(rawBody: String): PeqBand? {
    val body = rawBody.trim()
    val len = body.length
    if (len == 0) return null

    var p = 0
    while (p < len && body[p].isWhitespace()) p++
    if (p >= len) return null
    val tok0Start = p
    while (p < len && !body[p].isWhitespace()) p++
    val tok0End = p

    var typeStart = tok0Start
    var typeEnd = tok0End
    val enabled =
      when {
        tok0End - tok0Start == 2 && body.regionMatches(tok0Start, "ON", 0, 2, ignoreCase = true) -> {
          while (p < len && body[p].isWhitespace()) p++
          if (p >= len) return null
          typeStart = p
          while (p < len && !body[p].isWhitespace()) p++
          typeEnd = p
          true
        }
        tok0End - tok0Start == 3 && body.regionMatches(tok0Start, "OFF", 0, 3, ignoreCase = true) -> {
          while (p < len && body[p].isWhitespace()) p++
          if (p >= len) return null
          typeStart = p
          while (p < len && !body[p].isWhitespace()) p++
          typeEnd = p
          false
        }
        else -> true
      }

    val typeToken = body.substring(typeStart, typeEnd).uppercase(Locale.US)
    val filterType = TYPE_TOKENS[typeToken] ?: return null

    val freqHz = FC_REGEX.find(body)?.groupValues?.get(1)?.let(::parseFloatDecimal)?.toDouble() ?: return null
    val gainDb = GAIN_REGEX.find(body)?.groupValues?.get(1)?.let(::parseFloatDecimal) ?: 0f
    val q = Q_REGEX.find(body)?.groupValues?.get(1)?.let(::parseFloatDecimal)?.toDouble() ?: 0.7071067811865476

    return PeqBand(
      enabled = enabled,
      type = filterType,
      frequencyHz = freqHz,
      gainDb = gainDb,
      q = q,
    ).sanitized()
  }

  private fun parseFloatDecimal(raw: String): Float? {
    val trimmed = raw.trim()
    val normalized = if (',' in trimmed) trimmed.replace(',', '.') else trimmed
    val value = normalized.toFloatOrNull() ?: return null
    return value.takeIf { it.isFinite() }
  }

  fun generateProfileId(name: String): String {
    val slug =
      name.trim().lowercase(Locale.ROOT)
        .replace(NON_ALNUM_REGEX, "_")
        .trim('_')
        .ifEmpty { "peq" }
    return "peq_$slug"
  }
}
