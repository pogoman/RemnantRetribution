package remret;

import java.util.ArrayList;
import java.util.List;

import com.fs.starfarer.api.EveryFrameScript;
import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.CampaignFleetAPI;
import com.fs.starfarer.api.campaign.CargoAPI;
import com.fs.starfarer.api.campaign.CargoAPI.CargoItemType;
import com.fs.starfarer.api.campaign.LocationAPI;
import com.fs.starfarer.api.campaign.SectorEntityToken;
import com.fs.starfarer.api.campaign.SpecialItemData;
import com.fs.starfarer.api.campaign.comm.IntelInfoPlugin;
import com.fs.starfarer.api.campaign.econ.MarketAPI;
import com.fs.starfarer.api.campaign.econ.SubmarketAPI;
import com.fs.starfarer.api.campaign.rules.MemoryAPI;
import com.fs.starfarer.api.impl.campaign.CargoPodsEntityPlugin;
import com.fs.starfarer.api.impl.campaign.fleets.RouteManager;
import com.fs.starfarer.api.impl.campaign.intel.MessageIntel;
import com.fs.starfarer.api.impl.campaign.intel.events.BaseEventIntel.EventStageData;
import com.fs.starfarer.api.impl.campaign.intel.events.BaseHostileActivityFactor;
import com.fs.starfarer.api.impl.campaign.intel.events.EventFactor;
import com.fs.starfarer.api.impl.campaign.intel.events.HostileActivityEventIntel;
import com.fs.starfarer.api.impl.campaign.intel.events.HostileActivityEventIntel.HAERandomEventData;
import com.fs.starfarer.api.impl.campaign.intel.events.HostileActivityEventIntel.Stage;
import com.fs.starfarer.api.impl.campaign.intel.group.BaseFGAction;
import com.fs.starfarer.api.impl.campaign.intel.group.FleetGroupIntel;
import com.fs.starfarer.api.impl.campaign.procgen.themes.BaseAssignmentAI;
import com.fs.starfarer.api.util.Misc;

/**
 * "Prepare for removal": strips every object whose class lives in this mod's
 * jar out of the save, so the save still loads after the mod is disabled.
 * The save serializer writes whatever the sector graph references, and a
 * class it can no longer resolve on load is fatal - so everything holding a
 * remret.* instance must be cut loose:
 * <ul>
 * <li>the crisis factor (and its cause) inside vanilla's hostile activity
 *     event, plus any stage roll data and the "previous major event pick"
 *     that point at it;</li>
 * <li>retaliation strikes ({@link RemRetStrikeFGI}) - cancelled, fleets
 *     despawned, route dropped - including fleets still flying home after
 *     their intel ended, which hold the strike through their assignment AI;</li>
 * <li>vanilla raids (the recon probe) that report back to the factor -
 *     detached, they finish as plain vanilla raids;</li>
 * <li>Nexus / planetkiller intel and any sector scripts of this mod;</li>
 * <li>global memory entries holding any of the above;</li>
 * <li>Gate Control Fragments, whose item spec is defined by this mod.</li>
 * </ul>
 * Grudge, kill counts and the other persistent-data values are plain numbers
 * and strings - vanilla types, harmless without the mod - and are kept, so a
 * reinstall picks up where it left off.
 * <p>
 * Idempotent. Runs from {@link RemRetModPlugin#beforeGameSave()} and from
 * this transient script while the setting is on; every other part of the mod
 * checks {@link #isActive()} and stays dormant meanwhile.
 */
public class RemRetRemoval implements EveryFrameScript {

	public static boolean isActive() {
		return RemRetConfig.prepareRemoval();
	}

	// ---------------------------------------------------------------- script

	protected float sinceCheck = 0f;
	protected boolean announced = false;

	public boolean isDone() {
		return false;
	}

	public boolean runWhilePaused() {
		return true; // so loading and saving straight away, paused, still works
	}

	public void advance(float amount) {
		sinceCheck += amount;
		if (sinceCheck < 0.5f) return;
		sinceCheck = 0f;

		if (!isActive()) {
			announced = false;
			return;
		}
		// never despawn fleets out from under an open dialog or battle
		if (Global.getSector().getCampaignUI().getCurrentInteractionDialog() != null) return;

		Result r = purge();
		if (!announced || r.any()) {
			announced = true;
			announce(r);
		}
	}

	protected void announce(Result r) {
		String text = "Remnant Retribution is stripped from this save and dormant. "
				+ "Save the game, then disable the mod.";
		if (r.fragments > 0) {
			text += " " + r.fragments + " Gate Control Fragment"
					+ (r.fragments == 1 ? " was" : "s were") + " removed.";
		}
		if (r.strikeFleets > 0) {
			text += " The retaliation strike in progress was called off.";
		}
		MessageIntel msg = new MessageIntel(text, Misc.getHighlightColor());
		msg.setIcon(Global.getSector().getFaction("remnant").getCrest());
		Global.getSector().getCampaignUI().addMessage(msg);
	}

	// ----------------------------------------------------------------- purge

	public static class Result {
		public int crisisObjects = 0;
		public int raids = 0;
		public int strikeFleets = 0;
		public int intel = 0;
		public int scripts = 0;
		public int memory = 0;
		public int fragments = 0;

		public boolean any() {
			return crisisObjects + raids + strikeFleets + intel + scripts + memory + fragments > 0;
		}

		public String toString() {
			return "crisis " + crisisObjects + ", raids " + raids + ", strike fleets " + strikeFleets
					+ ", intel " + intel + ", scripts " + scripts + ", memory " + memory
					+ ", fragments " + fragments;
		}
	}

	/** Whether this object's class comes from this mod's jar. */
	protected static boolean isOurs(Object o) {
		return o != null && o.getClass().getName().startsWith("remret.");
	}

	public static Result purge() {
		Result r = new Result();
		if (Global.getSector() == null) return r;

		purgeRaids(r);          // first: needs the factor still reachable as listener
		purgeStrikeFleets(r);
		purgeCrisis(r);
		purgeIntelAndScripts(r);
		purgeMemory(r);
		purgeFragments(r);

		if (r.any()) {
			RemRetDebug.log("Removal purge: " + r);
			Global.getLogger(RemRetRemoval.class).info("[RemRet] Removal purge: " + r);
		}
		return r;
	}

	/** Every raid this mod launched or listens to: strikes go, others are detached. */
	protected static void purgeRaids(Result r) {
		for (IntelInfoPlugin p : new ArrayList<IntelInfoPlugin>(Global.getSector().getIntelManager().getIntel())) {
			if (!(p instanceof FleetGroupIntel)) continue;
			FleetGroupIntel fgi = (FleetGroupIntel) p;
			if (fgi instanceof RemRetStrikeFGI) {
				removeStrike(fgi, r);
			} else if (isOurs(fgi.getListener())) {
				fgi.setListener(null); // the recon probe: carries on as a vanilla raid
				r.raids++;
			}
		}
		RemRetNetwork.setDeathRattleStrike(false);
	}

	protected static void removeStrike(FleetGroupIntel fgi, Result r) {
		fgi.setListener(null);
		if (fgi.getRoute() != null) {
			RouteManager.getInstance().removeRoute(fgi.getRoute());
		}
		for (CampaignFleetAPI fleet : new ArrayList<CampaignFleetAPI>(fgi.getFleets())) {
			if (fleet.isAlive()) {
				fleet.despawn();
				r.strikeFleets++;
			}
		}
		fgi.getFleets().clear();
		Global.getSector().getIntelManager().removeIntel(fgi);
		Global.getSector().removeScript(fgi);
		r.raids++;
	}

	/**
	 * Fleets keep their raid through the assignment AI's delegate (the raid
	 * action, which holds the raid intel) - and keep it after the intel itself
	 * has ended and dropped out of the intel manager, while they fly home.
	 */
	protected static void purgeStrikeFleets(Result r) {
		for (LocationAPI loc : Global.getSector().getAllLocations()) {
			for (CampaignFleetAPI fleet : new ArrayList<CampaignFleetAPI>(loc.getFleets())) {
				if (fleet.isPlayerFleet()) continue;
				for (EveryFrameScript s : new ArrayList<EveryFrameScript>(fleet.getScripts())) {
					if (isOurs(s)) {
						fleet.removeScript(s);
						r.scripts++;
						continue;
					}
					if (!(s instanceof BaseAssignmentAI)) continue;
					Object delegate = ((BaseAssignmentAI) s).getDelegate();
					if (!(delegate instanceof BaseFGAction)) continue;
					FleetGroupIntel fgi = ((BaseFGAction) delegate).getIntel();
					if (fgi instanceof RemRetStrikeFGI) {
						fleet.despawn();
						r.strikeFleets++;
						break;
					}
					if (fgi != null && isOurs(fgi.getListener())) {
						fgi.setListener(null);
						r.raids++;
					}
				}
			}
		}
	}

	protected static void purgeCrisis(Result r) {
		HostileActivityEventIntel ha = HostileActivityEventIntel.get();
		if (ha == null) return;

		// impending events this mod rolled
		EventStageData major = ha.getDataFor(Stage.HA_EVENT);
		if (major != null && major.rollData instanceof HAERandomEventData
				&& isOurs(((HAERandomEventData) major.rollData).factor)) {
			ha.resetHA_EVENT();
			r.crisisObjects++;
		}
		EventStageData minor = ha.getDataFor(Stage.MINOR_EVENT);
		if (minor != null && minor.rollData instanceof HAERandomEventData
				&& isOurs(((HAERandomEventData) minor.rollData).factor)) {
			ha.resetRandomizedStage(minor);
			r.crisisObjects++;
		}
		RemRetData.setImpendingSourceSystemId(null);

		// the factor (with its cause) and any one-time factors of ours
		List<EventFactor> factors = ha.getFactors();
		for (EventFactor f : new ArrayList<EventFactor>(factors)) {
			if (isOurs(f)) {
				factors.remove(f);
				r.crisisObjects++;
			}
		}

		// The event remembers its last major-event pick (to avoid repeats) in a
		// protected field with no setter, which may still be our factor. With no
		// activity factors in the list, a roll picks nothing and returns before
		// touching the stage, having set that memory to null - no other effect.
		if (major != null) {
			List<EventFactor> saved = new ArrayList<EventFactor>(factors);
			for (EventFactor f : saved) {
				if (f instanceof BaseHostileActivityFactor) factors.remove(f);
			}
			try {
				ha.rollRandomizedStage(major);
			} finally {
				factors.clear();
				factors.addAll(saved);
			}
		}
	}

	protected static void purgeIntelAndScripts(Result r) {
		for (IntelInfoPlugin p : new ArrayList<IntelInfoPlugin>(Global.getSector().getIntelManager().getIntel())) {
			if (!isOurs(p)) continue;
			Global.getSector().getIntelManager().removeIntel(p);
			if (p instanceof EveryFrameScript) {
				Global.getSector().removeScript((EveryFrameScript) p);
			}
			r.intel++;
		}
		for (EveryFrameScript s : new ArrayList<EveryFrameScript>(Global.getSector().getScripts())) {
			if (!isOurs(s) || s instanceof RemRetRemoval) continue;
			Global.getSector().removeScript(s);
			r.scripts++;
		}
	}

	protected static void purgeMemory(Result r) {
		MemoryAPI mem = Global.getSector().getMemoryWithoutUpdate();
		for (String key : new ArrayList<String>(mem.getKeys())) {
			Object v = mem.get(key);
			if (isOurs(v)) {
				mem.unset(key);
				r.memory++;
			}
		}
		// the probe ref is a vanilla raid, but nothing reads it without the mod
		if (mem.contains(RemRetHostileActivityFactor.PROBE_KEY)) {
			mem.unset(RemRetHostileActivityFactor.PROBE_KEY);
			r.memory++;
		}
	}

	/** Gate Control Fragments: the item spec is this mod's, so they cannot stay. */
	protected static void purgeFragments(Result r) {
		r.fragments += removeFragments(Global.getSector().getPlayerFleet().getCargo());

		for (MarketAPI market : Global.getSector().getEconomy().getMarketsCopy()) {
			r.fragments += removeFragments(market);
		}
		for (LocationAPI loc : Global.getSector().getAllLocations()) {
			for (SectorEntityToken e : loc.getAllEntities()) {
				// abandoned stations and the like: storage markets outside the economy
				if (e.getMarket() != null && !e.getMarket().isInEconomy()) {
					r.fragments += removeFragments(e.getMarket());
				}
				if (e.getCustomPlugin() instanceof CargoPodsEntityPlugin) {
					r.fragments += removeFragments(e.getCargo());
				}
			}
		}
	}

	protected static int removeFragments(MarketAPI market) {
		int n = 0;
		for (SubmarketAPI sub : market.getSubmarketsCopy()) {
			n += removeFragments(sub.getCargoNullOk());
		}
		return n;
	}

	protected static int removeFragments(CargoAPI cargo) {
		if (cargo == null) return 0;
		SpecialItemData item = new SpecialItemData(RemRetGateCMD.ITEM_ID, null);
		int n = Math.round(cargo.getQuantity(CargoItemType.SPECIAL, item));
		if (n > 0) {
			cargo.removeItems(CargoItemType.SPECIAL, item, n);
		}
		return n;
	}
}
