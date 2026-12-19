package championship_bot;

import com.circus.bot.BotContext;
import com.circus.championship.ChampionshipBotBase;

/**
 * Championship Bot #2: S-Tier (AdaptiveStochasticBot, 0.25s) + Control & Denial BP Strategy.
 */
public final class GrandmasterDenialBot extends ChampionshipBotBase {
    public GrandmasterDenialBot(BotContext ctx) {
        super(
                ctx,
                "champ_s_denial",
                CombatTier.S,
                BpStrategy.DENIAL,
                "宗师·铁幕封锁 [S·稳健封锁]",
                "Grandmaster Denial [S·Denial]"
        );
    }

    public GrandmasterDenialBot() {
        this(null);
    }
}
