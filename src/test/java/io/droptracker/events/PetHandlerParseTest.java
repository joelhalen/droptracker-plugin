package io.droptracker.events;

import org.junit.Test;

import java.util.regex.Matcher;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * Tests the pet chat-message patterns exposed via {@code @VisibleForTesting}.
 * PET_REGEX gates local pet detection; CLAN_REGEX pulls the pet name and
 * milestone out of the clan broadcast.
 */
public class PetHandlerParseTest {

    @Test
    public void petRegexMatchesFunnyFeelingVariants() {
        assertTrue(PetHandler.PET_REGEX.matcher("You have a funny feeling like you're being followed.").matches());
        assertTrue(PetHandler.PET_REGEX.matcher("You have a funny feeling like you would have been followed...").matches());
        assertTrue(PetHandler.PET_REGEX.matcher("You feel something weird sneaking into your backpack.").matches());
    }

    @Test
    public void probitaPetIsNotADuplicate() {
        // Follower out + full inventory: the duplicate line prints for a NEW pet
        // that goes to Probita, next to its collection log line (bug #244).
        assertFalse(PetHandler.isDuplicatePet(true, true));
        assertTrue(PetHandler.isDuplicatePet(true, false));
        assertFalse(PetHandler.isDuplicatePet(false, false));
        assertFalse(PetHandler.isDuplicatePet(false, true));
    }

    @Test
    public void petRegexRejectsUnrelatedMessages() {
        assertFalse(PetHandler.PET_REGEX.matcher("You have completed a Treasure Trail.").matches());
        assertFalse(PetHandler.PET_REGEX.matcher("You feel a funny sensation.").matches());
    }

    @Test
    public void clanRegexExtractsUserPetAndMilestoneForFollow() {
        Matcher m = PetHandler.CLAN_REGEX.matcher(
                "Koeppy has a funny feeling like he would have been followed: Herbi at 500 kills.");
        assertTrue(m.find());
        assertEquals("Koeppy", m.group("user"));
        assertEquals("Herbi", m.group("pet"));
        assertEquals("500 kills", m.group("milestone"));
    }

    @Test
    public void clanRegexExtractsBackpackVariant() {
        Matcher m = PetHandler.CLAN_REGEX.matcher(
                "Big Man feels something weird sneaking into his backpack: Baby mole at 200 kills.");
        assertTrue(m.find());
        assertEquals("Big Man", m.group("user"));
        assertEquals("Baby mole", m.group("pet"));
        assertEquals("200 kills", m.group("milestone"));
    }

    // The Hueycoatl's line names the source and has no count.
    @Test
    public void clanRegexReadsPetWithSourceAndNoCount() {
        Matcher m = PetHandler.CLAN_REGEX.matcher(
                "Tookez has a funny feeling like she's being followed: Huberte from Hueycoatl.");
        assertTrue(m.find());
        assertEquals("Tookez", m.group("user"));
        assertEquals("Huberte", m.group("pet"));
        assertEquals(null, m.group("milestone"));

        m = PetHandler.CLAN_REGEX.matcher(
                "Grinder has a funny feeling like she's being followed: Ikkle hydra.");
        assertTrue(m.find());
        assertEquals("Ikkle hydra", m.group("pet"));
    }

    // Since the 2026-11-18 update the pronoun arrives stripped (ticket 544:
    // "Unknown Pet" posts because the pattern required it).
    @Test
    public void clanRegexReadsLinesWithoutAPronoun() {
        Matcher m = PetHandler.CLAN_REGEX.matcher(
                "Kipsteel feels something weird sneaking into backpack: Pet Snakeling at 38 killcount from Zulrah.");
        assertTrue(m.find());
        assertEquals("Kipsteel", m.group("user"));
        assertEquals("Pet Snakeling", m.group("pet"));
        assertEquals("38 killcount", PetHandler.clanMilestone(m));

        m = PetHandler.CLAN_REGEX.matcher("Irysca feels like acquired something special: Abyssal orphan");
        assertTrue(m.find());
        assertEquals("Abyssal orphan", m.group("pet"));
        assertEquals(null, PetHandler.clanMilestone(m));

        m = PetHandler.CLAN_REGEX.matcher(
                "Sir Helvas has a funny feeling like being followed: Maggot marquess at 35 kills from Maggot King.");
        assertTrue(m.find());
        assertEquals("Maggot marquess", m.group("pet"));
        assertEquals("35 kills", PetHandler.clanMilestone(m));
    }

    @Test
    public void clanRegexStillReadsPronounAndCountBeforeSource() {
        Matcher m = PetHandler.CLAN_REGEX.matcher(
                "Bwana Narc feels like she's acquired something special: Abyssal orphan");
        assertTrue(m.find());
        assertEquals("Bwana Narc", m.group("user"));
        assertEquals("Abyssal orphan", m.group("pet"));

        m = PetHandler.CLAN_REGEX.matcher(
                "Cerb Guy feels something weird sneaking into his backpack: Hellpuppy at 1,234 killcount from Cerberus.");
        assertTrue(m.find());
        assertEquals("Hellpuppy", m.group("pet"));
        assertEquals("1,234 killcount", PetHandler.clanMilestone(m));
    }

    // A stripped number leaves "at killcount": that is no milestone, and must
    // not end up in the pet name either.
    @Test
    public void emptyCountIsNoMilestone() {
        Matcher m = PetHandler.CLAN_REGEX.matcher(
                "Potato Skins has a funny feeling like would have been followed: Orion at completions.");
        assertTrue(m.find());
        assertEquals("Orion", m.group("pet"));
        assertEquals(null, PetHandler.clanMilestone(m));

        m = PetHandler.CLAN_REGEX.matcher(
                "Bluboar feels something weird sneaking into backpack: Sraracha at killcount from Sarachnis.");
        assertTrue(m.find());
        assertEquals("Sraracha", m.group("pet"));
        assertEquals(null, PetHandler.clanMilestone(m));
    }

    @Test
    public void milestoneKeepsItsUnit() {
        Matcher m = PetHandler.CLAN_REGEX.matcher(
                "Koeppy has a funny feeling like he would have been followed: Herbi at 500 kills.");
        assertTrue(m.find());
        assertEquals("500 kills", PetHandler.clanMilestone(m));
        m = PetHandler.CLAN_REGEX.matcher(
                "Fisher has a funny feeling like he's being followed: Heron at 12,000,000 XP.");
        assertTrue(m.find());
        assertEquals("Heron", m.group("pet"));
        assertEquals("12,000,000 XP", PetHandler.clanMilestone(m));
    }

    // Pet names come from the server's manifest ("pets": name -> kill-count boss).
    // Skilling pets have no boss and must still be recognised; chat spells
    // names in whatever case the game uses.
    @Test
    public void petKeyFindsManifestPetsIgnoringCase() {
        java.util.Map<String, String> pets = new java.util.HashMap<>();
        pets.put("Baby mole", "Giant Mole");
        pets.put("Heron", null);
        pets.put("Lil' zik", "Theatre of Blood");
        assertEquals("Baby mole", PetHandler.petKey(pets, "baby Mole"));
        assertEquals("Heron", PetHandler.petKey(pets, "Heron"));
        assertEquals("Lil' zik", PetHandler.petKey(pets, "Lil' Zik"));
        assertEquals(null, PetHandler.petKey(pets, "Dragon warhammer"));
        assertEquals(null, PetHandler.petKey(java.util.Collections.emptyMap(), "Baby mole"));
    }

    @Test
    public void clanBroadcastNameMatchesClientNameWithNonBreakingSpace() {
        // Client names carry U+00A0; sanitized chat carries a plain space.
        assertTrue(PetHandler.sameName("I M", "I\u00A0M"));
        assertTrue(PetHandler.sameName("big man", "Big_Man"));
        assertFalse(PetHandler.sameName("IM", "I M"));
        assertFalse(PetHandler.sameName("I M", null));
    }
}
