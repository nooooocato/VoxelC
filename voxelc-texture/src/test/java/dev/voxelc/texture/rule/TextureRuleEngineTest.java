package dev.voxelc.texture.rule;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.api.SpriteCompressionProfile;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for 3-tier layered semantic JSON texture rule parsing, precedence merging, glob
 * matching, canonical fingerprinting, and invalid-config fallback.
 */
class TextureRuleEngineTest {

    @Test
    void defaultsMapLowResToLosslessAndHighResToUastc() {
        TextureRuleResolver resolver = new TextureRuleResolver(TextureRuleConfig.defaults());

        ResolvedTextureRule vanillaBlock = resolver.resolve("minecraft:block/stone", 16, 16, false);
        assertEquals(SpriteCompressionProfile.LOSSLESS, vanillaBlock.colorProfile());
        assertEquals(SpriteCompressionProfile.LOSSLESS, vanillaBlock.alphaProfile());
        assertFalse(
                vanillaBlock.macroBlockEnabled(),
                "Non-cutout sprite should not enable macro-block mask");
        assertNull(vanillaBlock.debugTargetOverride());

        ResolvedTextureRule res32Cutout =
                resolver.resolve("minecraft:block/oak_leaves", 32, 32, true);
        assertEquals(SpriteCompressionProfile.LOSSLESS, res32Cutout.colorProfile());
        assertEquals(SpriteCompressionProfile.LOSSLESS, res32Cutout.alphaProfile());
        assertTrue(res32Cutout.macroBlockEnabled(), "32x32 cutout meets default enabledMinRes");
        assertEquals(8, res32Cutout.macroBlockCellSize());
        assertEquals(1, res32Cutout.macroBlockMaxMipThreshold());

        ResolvedTextureRule hdCutout =
                resolver.resolve("minecraft:block/oak_leaves", 128, 128, true);
        assertEquals(SpriteCompressionProfile.UASTC, hdCutout.colorProfile());
        assertEquals(SpriteCompressionProfile.UASTC, hdCutout.alphaProfile());
        assertTrue(hdCutout.macroBlockEnabled());
    }

    @Test
    void mergesThreeTiersDefaultsThenWildcardThenExactRegardlessOfArrayOrder() {
        String json =
                """
                {
                  "defaults": {
                    "losslessMaxRes": 32,
                    "highResColorProfile": "ETC1S",
                    "cutoutAlphaProfile": "UASTC",
                    "macroBlock": {
                      "enabled": true,
                      "enabledMinRes": 32,
                      "cellSize": 8,
                      "maxMipThreshold": 1
                    },
                    "alphaCutoff": 0.5
                  },
                  "overrides": [
                    {
                      "match": "minecraft:block/oak_leaves",
                      "colorProfile": "LOSSLESS",
                      "debugTargetOverride": "RGBA8_SRGB"
                    },
                    {
                      "match": "minecraft:block/*leaves*",
                      "colorProfile": "UASTC",
                      "macroBlockCellSize": 4,
                      "macroBlockMaxMipThreshold": 2
                    },
                    {
                      "match": "minecraft:block/*",
                      "alphaCutoff": 0.4
                    }
                  ],
                  "exactOverrides": {
                    "minecraft:block/birch_leaves": {
                      "macroBlockEnabled": false
                    }
                  }
                }
                """;

        TextureRuleConfig config = TextureRuleConfig.parseJson(json);
        TextureRuleResolver resolver = new TextureRuleResolver(config);

        // Exact match ("minecraft:block/oak_leaves") MUST beat later wildcard overrides,
        // while still inheriting unspecified fields (cellSize=4, maxMip=2, alphaCutoff=0.4) from
        // wildcards.
        ResolvedTextureRule oakLeaves =
                resolver.resolve("minecraft:block/oak_leaves", 256, 256, true);
        assertEquals(SpriteCompressionProfile.LOSSLESS, oakLeaves.colorProfile());
        assertEquals(SpriteCompressionProfile.UASTC, oakLeaves.alphaProfile());
        assertTrue(oakLeaves.macroBlockEnabled());
        assertEquals(4, oakLeaves.macroBlockCellSize());
        assertEquals(2, oakLeaves.macroBlockMaxMipThreshold());
        assertEquals(0.4f, oakLeaves.alphaCutoff(), 1e-6f);
        assertEquals("RGBA8_SRGB", oakLeaves.debugTargetOverride());

        // Wildcard match ("minecraft:block/*leaves*") overrides defaults (ETC1S -> UASTC)
        ResolvedTextureRule spruceLeaves =
                resolver.resolve("minecraft:block/spruce_leaves", 256, 256, true);
        assertEquals(SpriteCompressionProfile.UASTC, spruceLeaves.colorProfile());
        assertEquals(4, spruceLeaves.macroBlockCellSize());
        assertEquals(0.4f, spruceLeaves.alphaCutoff(), 1e-6f);
        assertNull(spruceLeaves.debugTargetOverride());

        // exactOverrides map entry disables macro-block while inheriting wildcard colorProfile
        ResolvedTextureRule birchLeaves =
                resolver.resolve("minecraft:block/birch_leaves", 256, 256, true);
        assertEquals(SpriteCompressionProfile.UASTC, birchLeaves.colorProfile());
        assertFalse(birchLeaves.macroBlockEnabled());

        // Non-leaves block inherits defaults highResColorProfile (ETC1S) and generic block wildcard
        // alphaCutoff
        ResolvedTextureRule stone = resolver.resolve("minecraft:block/stone", 128, 128, false);
        assertEquals(SpriteCompressionProfile.ETC1S, stone.colorProfile());
        assertEquals(0.4f, stone.alphaCutoff(), 1e-6f);

        // 16x16 cutout is below enabledMinRes=32
        ResolvedTextureRule smallFern = resolver.resolve("minecraft:block/fern", 16, 16, true);
        assertFalse(smallFern.macroBlockEnabled());
    }

    @Test
    void profileHintOverridesDefaultColorProfileUnlessOverriddenByRules() {
        String json =
                """
                {
                  "defaults": {
                    "losslessMaxRes": 32,
                    "highResColorProfile": "UASTC"
                  },
                  "overrides": [
                    {
                      "match": "mymod:block/forced_*",
                      "colorProfile": "ETC1S"
                    }
                  ]
                }
                """;
        TextureRuleResolver resolver = new TextureRuleResolver(TextureRuleConfig.parseJson(json));

        ResolvedTextureRule hinted =
                resolver.resolve(
                        "mymod:block/crystal", 16, 16, false, SpriteCompressionProfile.UASTC);
        assertEquals(SpriteCompressionProfile.UASTC, hinted.colorProfile());

        ResolvedTextureRule ruleWins =
                resolver.resolve(
                        "mymod:block/forced_tile",
                        64,
                        64,
                        false,
                        SpriteCompressionProfile.LOSSLESS);
        assertEquals(SpriteCompressionProfile.ETC1S, ruleWins.colorProfile());
    }

    @Test
    void wildcardQuestionMarkAndSpecialRegexCharsMatchSafely() {
        String json =
                """
                {
                  "overrides": [
                    {
                      "match": "mod.v1:block/ore_?",
                      "colorProfile": "ETC1S"
                    }
                  ]
                }
                """;
        TextureRuleResolver resolver = new TextureRuleResolver(TextureRuleConfig.parseJson(json));

        assertEquals(
                SpriteCompressionProfile.ETC1S,
                resolver.resolve("mod.v1:block/ore_a", 128, 128, false).colorProfile());
        // Dot must be literal, not regex wildcard
        assertEquals(
                SpriteCompressionProfile.UASTC,
                resolver.resolve("modXv1:block/ore_a", 128, 128, false).colorProfile());
        // ? matches exactly one character
        assertEquals(
                SpriteCompressionProfile.UASTC,
                resolver.resolve("mod.v1:block/ore_ab", 128, 128, false).colorProfile());
    }

    @Test
    void invalidJsonThrowsInStrictParseAndFallsBackToDefaultsInSafeParse() {
        String malformed = "{ \"defaults\": { \"losslessMaxRes\": [broken }";
        assertThrows(IllegalArgumentException.class, () -> TextureRuleConfig.parseJson(malformed));
        assertEquals(TextureRuleConfig.defaults(), TextureRuleConfig.parseJsonOrDefault(malformed));

        String invalidProfile =
                """
                {
                  "defaults": {
                    "highResColorProfile": "BC7_INVALID"
                  }
                }
                """;
        assertThrows(
                IllegalArgumentException.class, () -> TextureRuleConfig.parseJson(invalidProfile));
        assertEquals(
                TextureRuleConfig.defaults(), TextureRuleConfig.parseJsonOrDefault(invalidProfile));

        String invalidCellSize =
                """
                {
                  "defaults": {
                    "macroBlock": {
                      "cellSize": 0
                    }
                  }
                }
                """;
        assertThrows(
                IllegalArgumentException.class, () -> TextureRuleConfig.parseJson(invalidCellSize));
        assertEquals(
                TextureRuleConfig.defaults(),
                TextureRuleConfig.parseJsonOrDefault(invalidCellSize));

        assertEquals(TextureRuleConfig.defaults(), TextureRuleConfig.parseJsonOrDefault(null));
        assertEquals(TextureRuleConfig.defaults(), TextureRuleConfig.parseJsonOrDefault("   "));
    }

    @Test
    void canonicalFingerprintIsDeterministicAndSensitiveToRuleChanges() {
        TextureRuleResolver resolver = new TextureRuleResolver(TextureRuleConfig.defaults());
        ResolvedTextureRule a = resolver.resolve("minecraft:block/oak_leaves", 64, 64, true);
        ResolvedTextureRule b = resolver.resolve("minecraft:block/spruce_leaves", 64, 64, true);
        ResolvedTextureRule c = resolver.resolve("minecraft:block/oak_leaves", 16, 16, true);

        assertEquals(a.canonicalFingerprint(), b.canonicalFingerprint());
        assertNotEquals(a.canonicalFingerprint(), c.canonicalFingerprint());
        assertTrue(a.canonicalFingerprint().contains("color=UASTC"));
    }

    @Test
    void supportsNestedOverrideMacroBlockEscapesAndBoundsValidation() {
        String json =
                """
                {
                  "defaults": {
                    "losslessMaxRes": 16,
                    "alphaCutoff": 5e-1
                  },
                  "overrides": [
                    {
                      "match": "minecraft:block\\/oak_\\u006ceaves",
                      "alphaProfile": "ETC1S",
                      "macroBlock": {
                        "enabled": true,
                        "cellSize": 4,
                        "maxMipThreshold": 2
                      }
                    }
                  ],
                  "exactOverrides": {}
                }
                """;
        TextureRuleConfig config = TextureRuleConfig.parseJson(json);
        TextureRuleResolver resolver = new TextureRuleResolver(config);
        ResolvedTextureRule rule = resolver.resolve("minecraft:block/oak_leaves", 64, 64, true);

        assertEquals(SpriteCompressionProfile.ETC1S, rule.alphaProfile());
        assertEquals(4, rule.macroBlockCellSize());
        assertEquals(2, rule.macroBlockMaxMipThreshold());
        assertEquals(0.5f, rule.alphaCutoff(), 1e-6f);

        assertThrows(
                IllegalArgumentException.class,
                () -> resolver.resolve("minecraft:block/stone", 0, 16, false));
        assertThrows(IllegalArgumentException.class, () -> TextureRuleConfig.parseJson("[]"));
        assertThrows(
                IllegalArgumentException.class,
                () -> TextureRuleConfig.parseJson("{\"defaults\": {\"alphaCutoff\": 1.5}}"));
    }
}
