package championship_bot;

import com.circus.bot.BotContext;
import com.circus.championship.ChampionshipBotBase;

/**
 * Championship Bot #3: A-Tier (DeepSetsBot, 0.25s) + Counter-Synergy BP Strategy.
 */
public final class MasterCounterBot extends ChampionshipBotBase {
    public MasterCounterBot(BotContext ctx) {
        super(
                ctx,
                "champ_a_counter",
                CombatTier.A,
                BpStrategy.COUNTER,
                "大师·神经裂阵 [A·体系反制]",
                "Master Counter [A·Counter]"
        );
    }

    public MasterCounterBot() {
        this(null);
    }
}
