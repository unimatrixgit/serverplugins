# Soft desert block material finish

Owner explicitly requested all vanilla blocks redone with soft, desert-themed Dune materials, superseding the earlier cancelled stone-only task. This separate client layer reworks1293 existing assets/minecraft/textures/block PNG surfaces. Stone and sandstone use quieter broad strata; other block materials receive a warmer restrained palette and softer contrast, preserving functional colour differences and UV geometry. This is reproducible procedural material artwork, not1293 independently hand-drawn illustrations.

![Representative block surfaces, tiled2x2](soft-desert-blocks-preview.png)

The654 supplied item textures remain exactly as deployed0a. All other pack entries remain byte-pinned against the reviewed baseline: custom namespace, jerboa entity/item models, fonts, repaired atlas and MCGUI transport. The seven authentic spice block surfaces retain their original artwork. Entity sheets, worn armour and block-entity sheets are not reskinned. Runtime JARs and cached GUI icons remain unchanged; there are no gameplay/world/claim edits.

The generator is tools/generate-soft-desert-blocks.py, using the existing pinned artwork as input. Committed output hashes are in network/resource-pack/desert-blocks/inputs.json. Full-pack tests check the complete entry set, exact approved bytes, original dimensions and every alpha byte; animation metadata remains untouched. Renderer/client visual acceptance remains pending—file validation and this tiled preview do not prove in-game animation or visual acceptance.

Rollout uses the existing guarded GUI-only profile with byte-identical GUI selected as required, publishing a new immutable pack URL/hash and changing owned configuration/pins only. Do not deploy other rebuilt runtime JARs. No Crysknife/Echest/Exchange changes are included.

Grass/foliage/water UVs retain their runtime tint paths. The grass base preview is grayscale; actual biome tint still applies, so this pack does not promise uniform desert colours in every biome.
