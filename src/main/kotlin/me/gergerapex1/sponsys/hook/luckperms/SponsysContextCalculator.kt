package me.gergerapex1.sponsys.hook.luckperms

import me.gergerapex1.sponsys.Sponsys
import net.luckperms.api.context.ContextCalculator
import net.luckperms.api.context.ContextConsumer
import net.luckperms.api.context.ContextSet
import net.luckperms.api.context.ImmutableContextSet
import org.bukkit.entity.Player

class SponsysContextCalculator(private val plugin: Sponsys) : ContextCalculator<Player> {

    override fun calculate(target: Player, consumer: ContextConsumer) {
        consumer.accept("sponsys:platform", if (plugin.geyserHook.isBedrockPlayer(target)) "bedrock" else "java")

        val profile = plugin.db.getProfile(target.uniqueId) ?: return
        val tier = plugin.service.tierOf(profile.trustScore).lowercase()
        consumer.accept("sponsys:tier", tier)
        consumer.accept("sponsys:trust_score", profile.trustScore.toString())

        val sponsorship = plugin.db.getSponsorshipBySponsee(target.uniqueId)
        if (sponsorship != null) {
            consumer.accept("sponsys:sponsored", "true")
            consumer.accept("sponsys:graduated", (sponsorship.status == "GRADUATED").toString())
        } else {
            consumer.accept("sponsys:sponsored", "false")
            consumer.accept("sponsys:graduated", "false")
        }
    }

    override fun estimatePotentialContexts(): ContextSet {
        return ImmutableContextSet.builder()
            .add("sponsys:platform", "java")
            .add("sponsys:platform", "bedrock")
            .add("sponsys:tier", "unverified")
            .add("sponsys:tier", "member")
            .add("sponsys:tier", "sponsor")
            .add("sponsys:tier", "elder")
            .add("sponsys:sponsored", "true")
            .add("sponsys:sponsored", "false")
            .add("sponsys:graduated", "true")
            .add("sponsys:graduated", "false")
            .build()
    }
}
