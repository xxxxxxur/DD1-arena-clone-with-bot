package championship_bot;

import com.circus.bot.BotContext;
import com.circus.championship.ChampionshipBotBase;

/**
 * Championship Bot #1: S-Tier (AdaptiveStochasticBot, 0.25s) + Counter-Synergy BP Strategy.
 */
public final class GrandmasterCounterBot extends ChampionshipBotBase {
    public GrandmasterCounterBot(BotContext ctx) {
        super(
                ctx,
                "champ_s_counter",
                CombatTier.S,
                BpStrategy.COUNTER,
                "宗师·反制裂阵 [S·体系反制]",
                "Grandmaster Counter [S·Counter]"
        );
    }

    public GrandmasterCounterBot() {
        this(null);
    }
}
