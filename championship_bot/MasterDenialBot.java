package championship_bot;

import com.circus.bot.BotContext;
import com.circus.championship.ChampionshipBotBase;

/**
 * Championship Bot #4: A-Tier (DeepSetsBot, 0.25s) + Control & Denial BP Strategy.
 */
public final class MasterDenialBot extends ChampionshipBotBase {
    public MasterDenialBot(BotContext ctx) {
        super(
                ctx,
                "champ_a_denial",
                CombatTier.A,
                BpStrategy.DENIAL,
                "大师·神经铁幕 [A·稳健封锁]",
                "Master Denial [A·Denial]"
        );
    }

    public MasterDenialBot() {
        this(null);
    }
}
