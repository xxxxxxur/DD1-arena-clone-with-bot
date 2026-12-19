package championship_bot;

import com.circus.bot.BotContext;
import com.circus.championship.ChampionshipBotBase;

/**
 * Championship Bot #6: B+ Tier (CircusSearchBot, 0.25s) + Control & Denial BP Strategy.
 */
public final class ChallengerDenialBot extends ChampionshipBotBase {
    public ChallengerDenialBot(BotContext ctx) {
        super(
                ctx,
                "champ_b_denial",
                CombatTier.B_PLUS,
                BpStrategy.DENIAL,
                "挑战者·壁垒 [B+·稳健封锁]",
                "Challenger Denial [B+·Denial]"
        );
    }

    public ChallengerDenialBot() {
        this(null);
    }
}
