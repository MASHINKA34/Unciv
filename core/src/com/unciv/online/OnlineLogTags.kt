package com.unciv.online

import com.unciv.utils.Tag

/**
 * Unciv Online: log tags of our own game mechanics, so each one can be filtered in logcat
 * (`adb logcat -s UncivOnline UncivRepeatable UncivDevPanel UncivDebugWorld UncivRailGun UncivArmy UncivSpy UncivMines UncivUpdate UncivNuclear UncivSwarm UncivVolley UncivParadrop UncivMechanites UncivSoviet UncivTomb UncivResources UncivUndead UncivPack`).
 * [com.unciv.utils.Log.info] and [com.unciv.utils.Log.warn] are written in release builds too.
 */
object OnlineLogTags {
    /** Repeatable buildings ([com.unciv.models.ruleset.unique.UniqueType.Repeatable]): copies added and removed */
    val repeatable = Tag("UncivRepeatable")
    /** Developer mode: panel actions, console commands, developer resource supply */
    val devPanel = Tag("UncivDevPanel")
    /** Developer mode: setup of the "debug world" at game start */
    val debugWorld = Tag("UncivDebugWorld")
    /** Soviet railway guns ([RailwayGuns]): shots, refusals, shells spent */
    val railwayGuns = Tag("UncivRailGun")
    /** Stage 4 army and economy mechanics: exercises, workers on production, armies of great generals, forts as air bases, recon drones */
    val army = Tag("UncivArmy")
    /** Stage 5 spy operations ([SpyOperations]): choice and cancel, preparation, rolls, effects on cities, AI decisions */
    val espionage = Tag("UncivSpy")
    /** Stage 6 mines and sappers ([Mines]), unmanned boats and Shahed drones ([StrikeUnits]): mines laid, removed, set off, AI decisions */
    val mines = Tag("UncivMines")
    /** Stage 7 in-game APK update ([AppUpdater]): checks, server refusals, downloads, installation */
    val update = Tag("UncivUpdate")
    /** Stage 7 fusion and missile defense: fusion charges, thermonuclear blasts, detonations of captured or destroyed cities, ABM interceptions */
    val nuclear = Tag("UncivNuclear")
    /** Stage 8 Mechanites: swarms ([Swarms]: merges, splits, repairs, AI decisions) and the Recovery Protocol ([RecoveryProtocol]) */
    val swarm = Tag("UncivSwarm")
    /** Volleys of the Katyusha and the Rocket Artillery ([RocketVolleys]): target, scatter zone, every rocket, hits, refusals, AI decisions */
    val volley = Tag("UncivVolley")
    /** Paradrops ([Paradrops]): every drop, interceptions by anti-aircraft, pillages of the Diversant, its end after attacking a city */
    val paradrop = Tag("UncivParadrop")
    /** Pack 3 Mechanites: deaths, reanimations and revivals ([Revival]), squads and summons ([Squads]), weapon switches and chain lightning ([MechaniteWeapons]) */
    val mechanites = Tag("UncivMechanites")
    /** Pack 5 Soviet units ([SovietUnits], [AreaStrikes], [HealingBlocks]): zone strikes, scorched earth, grenades, high-explosive splash,
     *  crews, positions, auras, withdrawals, deaths of political officers, blocked healing */
    val soviet = Tag("UncivSoviet")
    /** Pack 4: tombs of the Mechanites ([MechaniteTombs]) - created, chance, rolls, rising squads, charges; the Plastuns ([Plastuns]) -
     *  revealed after attacks, ambushes, charges planted */
    val tomb = Tag("UncivTomb")
    /** Pack 7: the reserve of strategic resources ([ResourceReserve]) - income every turn, units paying for their construction,
     *  purchase, upgrade or transformation, units removed from queues for lack of resources */
    val resources = Tag("UncivResources")
    /** Stage 9 Undead: the Blight ([Blight]), necromancy and skeletons, possession, plague, poison, freeze, stench, auras */
    val undead = Tag("UncivUndead")
    /** Stage 9 packs of the Undead ([Packs]): merges, splits, attacks member by member, defenders, area damage, deaths, upkeep */
    val pack = Tag("UncivPack")
    val diplomacy = Tag("UncivDiplomacy")
}
