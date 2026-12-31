package foundry.support

import foundry.domainlayer.auth.domain.model.Actor
import foundry.domainlayer.channel.application.service.ProductionSettingsService
import foundry.domainlayer.channel.domain.model.VoiceSource
import foundry.domainlayer.speech.application.service.NarrationPlanService
import foundry.domainlayer.speech.application.service.PronunciationDictionaryService
import foundry.domainlayer.speech.domain.model.NarrationTrack
import foundry.domainlayer.speech.domain.model.PronunciationDictionary
import org.springframework.beans.factory.BeanFactory
import org.springframework.beans.factory.getBean
import org.springframework.jdbc.core.simple.JdbcClient
import java.util.UUID
import kotlin.jvm.optionals.getOrNull

private const val VOICE = "fake-ko"

/**
 * 앱이 만든 음성을 쓰는 채널. 만들 때 채널의 음성 방식을 바꾸므로 그 방식으로 승인할 대본보다 먼저 만든다. 음성 작업을 접수하는 API 가
 * 없어 계획은 유스케이스로, 음성은 SQL 로 만든다. [actor] 는 채널의 OWNER 다.
 */
class AppNarration(beans: BeanFactory, private val actor: Actor, private val channel: UUID) {
    private val jdbc = beans.getBean<JdbcClient>()
    private val plans = beans.getBean<NarrationPlanService>()
    private val dictionaries = beans.getBean<PronunciationDictionaryService>()

    init {
        val settings = beans.getBean<ProductionSettingsService>()
        val current = settings.get(actor, channel)
        val values = current.values.copy(voiceId = VOICE, chosenVoiceSource = VoiceSource.APP_SPEECH)
        settings.save(actor, channel, current.version, values, "trace")
    }

    /** 유효한 승인과 지금 사전으로 저장한 줄 계획. */
    fun plan(revision: UUID): NarrationTrack = plans.plan(channel, revision)

    /** 음성이 없는 줄에 [NARRATION_WAV] 를 만든 것처럼 넣는다. 파일 ID 를 줄 순서로 돌려준다. */
    fun speak(track: NarrationTrack, lineNos: Iterable<Int> = track.lines.map { it.lineNo }, durationMs: Int = 700): List<UUID> =
        lineNos.map { track.lines[it - 1] }.map { line ->
            jdbc.sql("SELECT asset_id FROM narration_lines WHERE channel_id = ? AND line_key = ?").params(channel, line.lineKey)
                .query(UUID::class.java).optional().getOrNull() ?: jdbc.addNarrationVoice(channel, line, VOICE, durationMs)
        }

    /** 발음 사전 전체를 [entries] 로 바꾼다. */
    fun pronounce(vararg entries: Pair<String, String>) {
        val version = dictionaries.get(actor, channel)?.version ?: 0
        dictionaries.save(actor, channel, version, PronunciationDictionary(mapOf(*entries)), "trace")
    }
}
