package forge.game;

import forge.StaticData;
import forge.game.card.Card;
import forge.game.keyword.Keyword;
import forge.game.player.RegisteredPlayer;
import forge.game.staticability.StaticAbilityLayer;
import forge.game.zone.ZoneType;
import forge.gui.GuiBase;
import forge.model.FModel;
import forge.mtga.forge.ForgeSmoke;
import forge.mtga.forge.HeadlessGui;
import forge.player.GamePlayerUtil;

import java.io.File;
import java.util.List;
import java.util.Map;

public final class CastOriginFixture {
    private CastOriginFixture() {}

    public static void main(String[] args) {
        check(true, "Card.YouCtrl+wasCastFromExile", ZoneType.Hand);
        check(false, "Card.YouCtrl+wasCastFromExile", ZoneType.Exile);
        check(true, "Card.wasCastFromGraveyard,Card.wasCastFromExile", ZoneType.Hand);
        check(false, "Card.wasCastFromGraveyard,Card.wasCastFromExile", ZoneType.Graveyard);
        check(false, "Card.wasCastFromExile,Card.YouCtrl", ZoneType.Hand);
        check(false, "!Card.wasCastFromExile", ZoneType.Hand);
        check(false, "Card.wasCastFromExileByYou", ZoneType.Hand);
        check(false, "Card.YouCtrl", ZoneType.Hand);
        check(false, null, ZoneType.Hand);
        check(false, "Card.wasCastFromExile", null);
        GuiBase.setInterface(new HeadlessGui(new File(args[0])));
        FModel.initialize(null, null);
        var deck = ForgeSmoke.deck("Stack grant fixture", Map.of("Island", 60));
        var a = new RegisteredPlayer(deck).setPlayer(GamePlayerUtil.createAiPlayer("Caster", 1, ""));
        var b = new RegisteredPlayer(deck).setPlayer(GamePlayerUtil.createAiPlayer("Opponent", 1, ""));
        var game = new Match(new GameRules(GameType.Constructed), List.of(a, b), "Stack grants").createGame();
        var caster = game.getPlayers().get(0);
        var cards = StaticData.instance().getCommonCards();
        var sorcerer = Card.fromPaperCard(cards.getUniqueByName("Wild-Magic Sorcerer"), caster);
        caster.getZone(ZoneType.Battlefield).add(sorcerer);
        assertEquals(false, game.getAction().hasStaticAbilityAffectingZone(ZoneType.Stack, StaticAbilityLayer.ABILITIES, ZoneType.Hand),
                "Ignore this stack grant for hand casts when the stack is empty");
        assertEquals(true, game.getAction().hasStaticAbilityAffectingZone(ZoneType.Stack, StaticAbilityLayer.ABILITIES, ZoneType.Exile),
                "Keep simulation for the eligible exile cast");

        var spell = Card.fromPaperCard(cards.getUniqueByName("Divination"), caster);
        var ability = spell.getFirstSpellAbility();
        ability.setActivatingPlayer(caster);
        spell.setCastSA(ability);
        spell.setCastFrom(caster.getZone(ZoneType.Exile));
        game.getStackZone().add(spell);
        game.getAction().checkStaticAbilities(false);
        assertEquals(true, spell.hasKeyword(Keyword.CASCADE), "Exile spell receives cascade");
        assertEquals(true, game.getAction().hasStaticAbilityAffectingZone(ZoneType.Stack, StaticAbilityLayer.ABILITIES, ZoneType.Hand),
                "Preserve full evaluation when another spell on the stack can receive the grant");
        spell.setCastFrom(caster.getZone(ZoneType.Hand));
        game.getAction().checkStaticAbilities(false);
        assertEquals(false, spell.hasKeyword(Keyword.CASCADE), "Hand spell does not receive cascade");
        assertEquals(false, game.getAction().hasStaticAbilityAffectingZone(ZoneType.Stack, StaticAbilityLayer.ABILITIES, ZoneType.Hand),
                "Skip only when both the candidate and the existing spell are ineligible");
        System.out.println("Cast-origin exclusion checks passed.");
    }

    private static void assertEquals(boolean expected, boolean actual, String description) {
        if (actual != expected) throw new AssertionError(description);
    }

    private static void check(boolean expected, String affected, ZoneType origin) {
        if (GameAction.excludesCastOrigin(affected, origin) != expected) {
            throw new AssertionError(affected + " from " + origin + " expected exclusion=" + expected);
        }
    }
}
