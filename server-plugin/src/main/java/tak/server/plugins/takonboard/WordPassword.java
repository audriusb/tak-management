package tak.server.plugins.takonboard;

import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Generated passwords people can remember and write down: three short
 * English words, each capitalised, then three digits, e.g.
 * "RiverLampStone472".
 *
 * Strength: the list has ~600 distinct words, so 3 words + 3 digits give
 * about 3 * log2(600) + log2(1000) ~ 37 bits. Fine against online guessing
 * only if the login rate is limited (Keycloak brute-force detection);
 * offline cracking of a leaked hash would be feasible.
 *
 * Words: common, 3-5 letters, easy to spell and say, no homophones-heavy
 * or offensive ones, nothing that looks like a digit (no "one", "ten").
 */
final class WordPassword {

    private static final String WORDS =
            "able acid acorn actor alarm album alley amber angle ankle apple"
            + " apron arch arena arrow ash aspen atlas attic aunt award axe"
            + " bacon badge bagel baker bald ball bamboo band bank barn base"
            + " basin beach beam bean bear beard bee beet bell belt bench berry"
            + " bike bird blade blank blaze blend blink block bloom blue board"
            + " boat body bolt bone book boot boss bowl box brain brake brass"
            + " bread brick bride brook broom brush bud buddy bulb bull bunny"
            + " burst bush cabin cable cake calm camel camp candy cane canoe"
            + " cape card cargo carol carp cart cash cast cedar chain chair"
            + " chalk charm chart chef cherry chess chest chick chili chin"
            + " chip cider cliff clock cloth cloud clove clown coach coal"
            + " coast coat cobra cocoa code coin comet coral cord corn couch"
            + " cove cow crab crane crate creek crisp crow crown crumb cube"
            + " cup curl daisy dance dawn deer delta desk dew dial diary dice"
            + " dime diner disk dock dog doll dome door dove draft dragon drum"
            + " duck dune dust eagle earth easel echo edge eel elbow elf elk"
            + " elm ember emu  fable face fair fairy fall fan farm fawn"
            + " feast fern ferry field fig film finch fire fish flag flame"
            + " flash flute foam fog folk font food forge fork fort fox frame"
            + " frog frost fruit fudge fuel gale game gate gear gecko gem"
            + " ghost giant gift ginger glass globe glove glow goat gold golf"
            + " goose gourd grain grape grass gravy green grill grove guard"
            + " guest guide gull habit hall ham hammer hand harp hat hawk hay"
            + " hazel heart hedge helm hen herb hero heron hill hinge hive"
            + " honey hood hook hoop horn horse hotel house husky hut ice icon"
            + " igloo ink inlet iron isle ivory ivy jade jam jar jazz jeans"
            + " jelly jet jewel judge jug juice jumbo kale kayak kelp kettle"
            + " key kid king kite kiwi knee knife knot koala label lace ladder"
            + " lake lamb lamp lane lark laser latch lava lawn leaf ledge lemon"
            + " lens lever lid light lilac lily lime lion lip llama loaf lobby"
            + " lock lodge loft log lotus lunar lunch lynx magic maize mango"
            + " manor map maple marble marsh mask mast meadow medal melon mesa"
            + " metal mint mist mitt moat mole monk moon moose moss moth motor"
            + " mouse mud mug mule music nest net noble noodle north notch"
            + " novel nut oak oar oasis ocean olive onion opal orbit orca otter"
            + " oven owl ox pace paddle page paint palm pan panda paper park"
            + " path peach pear pearl pecan pedal pen penny pepper piano pier"
            + " pig pilot pine pipe pixel pizza plain plane plank plant plate"
            + " plaza plum poem polar pond pony pool poppy port pot pouch"
            + " prism prize puma pump pupil puppy quail quart queen quest"
            + " quilt rabbit radar radio raft rain ram ranch raven ray razor"
            + " reed reef ridge ring river road robin robot rock rocket roof"
            + " room root rope rose ruby rug ruler sage sail salad salmon salt"
            + " sand satin sauce scale scarf scout seal seed shade shark shed"
            + " sheep shelf shell ship shirt shoe shore silk silver sink skate"
            + " ski sky sled slope smoke snail snake snow soap sock sofa soil"
            + " solar song soup spark spice spike spoon sport spray spring"
            + " spruce squid stage stair stamp star steam steel stem stone"
            + " stool storm stove straw stream street sugar suit summer sun"
            + " swan sweet swing table tail tank tape taxi tea teddy tent"
            + " thorn thumb tide tiger tile timber toast token tomato tool"
            + " topaz torch tower town toy track trail train tray tree tribe"
            + " trout truck tulip tuna tunnel turtle tusk twig uncle"
            + " unit urban valley van vapor vase vault velvet vine violet"
            + " viper visor voice wagon walnut walrus wand water wave wax whale"
            + " wheat wheel whip willow wind window wing winter wire wolf wood"
            + " wool yacht yak yard yarn year yeti yoga yolk zebra zinc zone";

    private static final List<String> LIST;

    static {
        // Dedupe (a word typed twice would only lower the real list size).
        final Set<String> set = new LinkedHashSet<>();
        for (String w : WORDS.trim().split("\\s+"))
            set.add(w);
        LIST = new ArrayList<>(set);
    }

    private static final SecureRandom RANDOM = new SecureRandom();

    private WordPassword() {
    }

    static String generate() {
        final StringBuilder b = new StringBuilder();
        for (int i = 0; i < 3; i++) {
            final String w = LIST.get(RANDOM.nextInt(LIST.size()));
            b.append(Character.toUpperCase(w.charAt(0))).append(w, 1,
                    w.length());
        }
        // Exactly three digits, leading zeros allowed ("007").
        b.append(String.format("%03d", RANDOM.nextInt(1000)));
        return b.toString();
    }

    /** Distinct words (for the strength figure in the log). */
    static int size() {
        return LIST.size();
    }
}
