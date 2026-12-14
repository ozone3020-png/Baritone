# MC 26.3 & Baritone 1.20.0 API Cheatsheet
Do not re-run `javap` or `unzip` on jars for anything listed below.

## Environment & Paths
- Minecraft: `26.3` | Fabric Loader: `0.20.1` | Fabric API: `0.169.0+26.3` | Loom: `1.19-SNAPSHOT` | Java: `25`
- Baritone jar: `/home/upset/Projects/Baritone/baritone-api-fabric-1.20.0.jar`
- Mapped MC jar (only if verifying a new symbol): `~/.gradle/caches/fabric-loom/minecraftMaven/net/minecraft/minecraft-merged-deobf/26.3/minecraft-merged-deobf-26.3.jar`
- Prism instance: `~/.local/share/PrismLauncher/instances/26.3(1)/minecraft/`

## Baritone API (`baritone.api.*`)
- Entrypoint: `BaritoneAPI.getProvider().getPrimaryBaritone()` -> `IBaritone`
- Processes: `getMineProcess()`, `getGetToBlockProcess()`, `getExploreProcess()`, `getCustomGoalProcess()`, `getBuilderProcess()`, `getFollowProcess()`, `getFarmProcess()`, `getPathingControlManager().registerProcess(IBaritoneProcess)`
- Pathing: `getPathingBehavior()` -> `isPathing()`, `hasPath()`, `getGoal()`, `cancelEverything()`, `forceCancel()`, `estimatedTicksToGoal()`, `getCurrent()`
- Context (`IPlayerContext`): `minecraft()`, `player()`, `playerController()`, `world()`, `entitiesStream()`, `playerFeet()`, `playerRotations()`, `objectMouseOver()`
- Scanner: `BaritoneAPI.getProvider().getWorldScanner().scanChunkRadius(ctx, List<Block>, max, yLevel, maxRange)`
- Controller (`IPlayerController`): `windowClick(containerId, slot, button, ContainerInput, player)`, `syncHeldItem()`, `processRightClickBlock(...)`, `processRightClick(...)`, `clickBlock(pos, dir)`, `onPlayerDamageBlock(pos, dir)`, `getBlockReachDistance()`
- Aim (`RotationUtils`): `calcRotationFromVec3d(eye, target, curRot)`, `reachable(ctx, pos, reach, wouldSneak)`, `reachableOffset(...)`, `reachableCenter(...)`
- Key `BaritoneAPI.getSettings()` flags:
  - Movement: `allowBreak`, `allowPlace`, `allowSprint`, `allowInventory`, `allowWaterBucketFall`, `allowParkour`, `allowParkourAscend`, `allowParkourPlace`, `allowDiagonalAscend`, `allowDiagonalDescend`, `allowDownward`, `sprintAscends`, `sprintInWater`, `maxFallHeightNoWater`, `maxFallHeightBucket`
  - Tuning: `costHeuristic`, `primaryTimeoutMS`, `failureTimeoutMS`, `movementTimeoutTicks`, `mineGoalUpdateInterval`, `allowOnlyExposedOres`, `mineScanDroppedItems`, `avoidance`, `mobAvoidanceCoefficient`, `blocksToAvoid`, `blocksToDisallowBreaking`, `acceptableThrowawayItems`

## Minecraft 26.3 Verified Classes & Signatures
- Dimensions (`Level`): `Level.OVERWORLD`, `Level.NETHER`, `Level.END`, `level.dimension()`
- Entities:
  - `net.minecraft.world.entity.monster.Enderman` (lowercase `m`), `Endermite`, `Blaze`
  - `net.minecraft.world.entity.monster.piglin.Piglin`, `PiglinBrute`, `AbstractPiglin`
  - `net.minecraft.world.entity.animal.sheep.Sheep`, `animal.golem.IronGolem`
  - `net.minecraft.world.entity.projectile.EyeOfEnder` (`signalTo(Vec3)`)
  - `net.minecraft.world.entity.item.ItemEntity`
  - `net.minecraft.world.entity.boss.enderdragon.EnderDragon` (`head`, `getSubEntities()`, `getPhaseManager()`), `EndCrystal`, `EnderDragonPhase` (`HOLDING_PATTERN`, `LANDING_APPROACH`, `LANDING`, `SITTING_FLAMING`, `SITTING_SCANNING`, `SITTING_ATTACKING`, `DYING`), `DragonPhaseInstance.isSitting()`
  - `Entity`: `getId()`, `position()`, `getDeltaMovement()`, `isRemoved()`, `level()`
- Interaction (`MultiPlayerGameMode`): `attack(player, entity)`, `useItem(player, hand)`, `useItemOn(localPlayer, hand, blockHitResult)`, `startDestroyBlock(pos, dir)`, `continueDestroyBlock(pos, dir)`
- Inventory & Menus:
  - `ContainerInput` (`PICKUP`, `QUICK_MOVE`, `SWAP`), `player.getInventory().getSelectedSlot()`, `setSelectedSlot(int)`
  - `AbstractFurnaceMenu` (`isLit()`, `getBurnProgress()`, `getLitProgress()`), `FurnaceMenu`, `CraftingMenu.RESULT_SLOT`
  - Screens: `WinScreen`, `DeathScreen`
- Verified `Items`: `RAW_IRON`, `IRON_INGOT`, `GOLD_INGOT`, `DIAMOND`, `COBBLESTONE`, `COBBLED_DEEPSLATE`, `NETHERRACK`, `FLINT`, `FLINT_AND_STEEL`, `BUCKET`, `WATER_BUCKET`, `LAVA_BUCKET`, `OBSIDIAN`, `ENDER_PEARL`, `BLAZE_ROD`, `BLAZE_POWDER`, `ENDER_EYE`, `CRAFTING_TABLE`, `FURNACE`, `STONE_PICKAXE`, `STONE_SWORD`, `IRON_PICKAXE`, `IRON_SWORD`, `DIAMOND_PICKAXE`, `STRAW_BED` (not in `BEDS` tag)
- Verified `Blocks`: `STONE`, `DEEPSLATE`, `BEDROCK`, `WATER`, `LAVA`, `GRAVEL`, `IRON_ORE`, `DEEPSLATE_IRON_ORE`, `DIAMOND_ORE`, `DEEPSLATE_DIAMOND_ORE`, `OBSIDIAN`, `SPAWNER`, `CRAFTING_TABLE`, `FURNACE`, `NETHER_PORTAL`, `NETHER_BRICKS`, `END_PORTAL`, `END_PORTAL_FRAME` (`EndPortalFrameBlock.HAS_EYE`), `WARPED_NYLIUM`
- Tags: `BlockTags` (`LOGS`, `BEDS`, `BASE_STONE_OVERWORLD`); `ItemTags` (`LOGS`, `PLANKS`, `BEDS`, `STONE_TOOL_MATERIALS`, `STONE_CRAFTING_MATERIALS`, `SWORDS`, `PICKAXES`)
- Server locate (`ServerLevel`): `findNearestMapStructure` (`StructureTags.RUINED_PORTAL`, `StructureTags.EYE_OF_ENDER_LOCATED`, `BuiltinStructures.FORTRESS`, `BuiltinStructures.BASTION_REMNANT`), `findClosestBiome3d(h -> h.is(Biomes.WARPED_FOREST), ...)`