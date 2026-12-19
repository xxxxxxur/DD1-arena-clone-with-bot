package championship_bot;

import com.circus.bot.BotContext;
import com.circus.championship.ChampionshipBotBase;

/**
 * Championship Bot #5: B+ Tier (CircusSearchBot, 0.25s) + Counter-Synergy BP Strategy.
 */
public final class ChallengerCounterBot extends ChampionshipBotBase {
    public ChallengerCounterBot(BotContext ctx) {
        super(
                ctx,
                "champ_b_counter",
                CombatTier.B_PLUS,
                BpStrategy.COUNTER,
                "挑战者·锐锋 [B+·体系反制]",
                "Challenger Counter [B+·Counter]"
        );
    }

    public ChallengerCounterBot() {
        this(null);
    }
}
