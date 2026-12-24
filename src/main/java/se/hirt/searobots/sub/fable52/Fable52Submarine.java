package se.hirt.searobots.sub.fable52;

import se.hirt.searobots.api.BattleArea;
import se.hirt.searobots.api.ContactEstimate;
import se.hirt.searobots.api.ExplosionEvent;
import se.hirt.searobots.api.FiringSolution;
import se.hirt.searobots.api.MatchConfig;
import se.hirt.searobots.api.MatchContext;
import se.hirt.searobots.api.Purpose;
import se.hirt.searobots.api.SonarContact;
import se.hirt.searobots.api.StrategicWaypoint;
import se.hirt.searobots.api.SubmarineController;
import se.hirt.searobots.api.SubmarineInput;
import se.hirt.searobots.api.SubmarineOutput;
import se.hirt.searobots.api.TerrainMap;
import se.hirt.searobots.api.TorpedoController;
import se.hirt.searobots.api.TorpedoLaunchCommand;
import se.hirt.searobots.api.Vec3;
import se.hirt.searobots.api.Waypoint;

import java.util.ArrayList;
import java.util.List;

/**
 * Fable 5.2: a clean-room SeaRobots attack submarine.
 * <p>
 * The boat fights on one idea: <i>a torpedo duel is decided before anyone fires</i>. A torpedo
 * outruns a submarine only for four minutes, and a submarine needs most of a minute to turn around,
 * so whether a shot connects depends on range, on where the target's bow points, on how fast it is
 * already going and on how much sea room it has. The boat therefore keeps asking two questions:
 * <ul>
 * <li><i>If the enemy fired now, could I still run out his weapon?</i> ({@link EscapePlanner}) It
 * manoeuvres to keep the answer "yes", and the moment a weapon is actually in the water it runs the
 * route that answer was based on.</li>
 * <li><i>If I fired now, could he run out mine?</i> ({@link Engagement}) It fires when the answer
 * is "no" - or, against an opponent who has not shown that he runs, when a straight shot will get
 * there.</li>
 * </ul>
 * Everything is found and followed with active sonar: every ping gives position, depth and range
 * of the enemy and of every torpedo in line of sight.
 */
public class Fable52Submarine implements SubmarineController {

	private static final double COMBAT_DEPTH = -65.0;
	private static final double SEARCH_DEPTH = -45.0;
	private static final double TORPEDO_SPEED = 22.5;
	/** Longest a weapon of ours can stay dangerous: it glides between sprints (seconds). */
	private static final double OWN_WEAPON_LIFE = 1600.0;

	// ── Match ──
	private MatchConfig config;
	private TerrainMap terrain;
	private BattleArea area;
	private SeaChart chart;
	private Helm helm;
	private Navigator nav;
	private Lookout lookout;
	private SearchChart search;
	private static final boolean NEW_SEARCH = true;
	private static final boolean TIGHT_FUSE = true;
	private static final boolean FINISH = true;
	private long searchPlannedTick;
	private EscapePlanner escape;
	private final EnemyTrack enemy = new EnemyTrack();
	private final WeaponPlot plot = new WeaponPlot();
	private final Engagement sim = new Engagement();
	private final List<StrategicWaypoint> objectives = new ArrayList<>();
	private int objectiveIndex;

	// ── Own state, refreshed every tick ──
	private long tick;
	private double x, y, z, heading, speed, yawRate, hpRatio;
	private int torpedoes;

	// ── Weapons bookkeeping ──
	private int salvoLeft;
	private long nextShotTick;
	private long lastLaunchTick;
	private double enemyHp;
	private boolean enemyDead;
	private long enemyDeadTick;
	private int ownHits;
	private double lastFuse;
	/** Ticks at which our weapons left, and how many of ours have since been heard to detonate. */
	private final long[] launchTicks = new long[16];
	private final double[] launchFuses = new double[16];
	private int launches, ownDetonations;
	/** What the enemy does when shot at: 0 unknown, 1 runs, -1 does not. */
	private int enemyRuns;
	private boolean enemyRunsObserved;
	/** Enemy weapons counted so far: never more than he has really fired. */
	private int enemyLaunched, salvoPeak;
	private long lastHostileEchoTick;
	/** Enemy active sonar pings heard, and since when we have been listening for them. */
	private int enemyPings;
	private long enemyPingTick, firstContactTick;
	private int hitsAtLastSalvo;
	private boolean salvoJudged = true;

	// ── Tactical memory ──
	private int side = 1;
	private long sideUntil;
	private long suspectUntil;
	private double suspectBearing;
	private boolean escapable = true, comfortable = true, canKill, straightHit, nearMiss;
	private long assessedTick, escapeCheckedTick, evadePlannedTick;
	private boolean evadeRouteValid;
	private final double[] runX = new double[48];
	private final double[] runY = new double[48];
	private int runLength, runIndex;
	private long searchUntil;
	private boolean pingedLastTick;
	private boolean gotEnemyEcho;
	/** The enemy has so little hull left that he can neither outrun us nor a weapon. */
	private boolean crippled;
	private boolean hitPlaced;
	private boolean urgent;
	private boolean cornerShot;
	private double enemyPingBearing;
	private String mode = "INIT";

	@Override
	public String name() {
		return "Fable 5.2";
	}

	@Override
	public String shortName() {
		return "F5";
	}

	@Override
	public TorpedoController createTorpedoController() {
		return new Fable52Torpedo();
	}

	@Override
	public void onMatchStart(MatchContext context) {
		config = context.config();
		terrain = context.terrain();
		area = config.battleArea();
		chart = new SeaChart(terrain, area);
		helm = new Helm(terrain, area, chart, config.startingHp());
		nav = new Navigator(chart);
		lookout = new Lookout(chart);
		search = NEW_SEARCH ? new SearchChart(chart) : null;
		searchPlannedTick = -100000;
		escape = new EscapePlanner(chart);
		enemy.reset();
		plot.reset();
		enemyHp = config.startingHp();
		enemyDead = false;
		ownHits = launches = ownDetonations = 0;
		enemyRuns = 0;
		enemyRunsObserved = false;
		enemyLaunched = salvoPeak = 0;
		lastHostileEchoTick = -100000;
		enemyPings = 0;
		enemyPingTick = -100000;
		firstContactTick = -1;
		salvoJudged = true;
		salvoLeft = 0;
		lastFuse = 17.0;
		lastLaunchTick = -100000;
		suspectUntil = -1;
		searchUntil = -1;
		assessedTick = escapeCheckedTick = evadePlannedTick = -100000;
		escapable = comfortable = true;
		canKill = straightHit = nearMiss = false;
		runLength = 0;
		evadeRouteValid = false;
	}

	@Override
	public void setObjectives(List<StrategicWaypoint> mandatory) {
		objectives.clear();
		if (mandatory != null) {
			objectives.addAll(mandatory);
		}
		objectiveIndex = 0;
	}

	// ── Main loop ────────────────────────────────────────────────────

	@Override
	public void onTick(SubmarineInput in, SubmarineOutput out) {
		tick = in.tick();
		var self = in.self();
		Vec3 pos = self.pose().position();
		x = pos.x();
		y = pos.y();
		z = pos.z();
		heading = self.pose().heading();
		speed = self.surgeSpeed();
		yawRate = self.velocity().angular().z();
		hpRatio = Geo.clamp(self.hp() / (double) config.startingHp(), 0, 1);
		torpedoes = self.torpedoesRemaining();

		hitPlaced = false;
		hearExplosions(in);
		gotEnemyEcho = hitPlaced;
		readActiveReturns(in);
		if (NEW_SEARCH) {
			search.grow(tick);
			if (gotEnemyEcho) {
				search.near(enemy.x, enemy.y, 300 + 0.04 * enemy.lastFixRange);
			} else if (pingedLastTick) {
				search.swept(tick, x, y, z); // an empty ping still says where he is not
			}
		} else if (pingedLastTick && !gotEnemyEcho) {
			lookout.swept(tick, x, y, z); // an empty ping still says where he is not
		}
		readPassive(in);
		plot.expire(tick);
		if (!enemyDead && enemy.valid && enemy.steadyFixes >= 4 && enemy.fixAgeSeconds(tick) < 3) {
			// A hurt boat is a slow boat: one that still makes this speed has at least this much hull left.
			double v = enemy.speed() - 2.0;
			if (v > 8.3) {
				double ratio = Math.sqrt((Geo.sq(v / 15.0) - 0.3) / 0.7);
				enemyHp = Math.max(enemyHp, Math.min(1.0, ratio) * config.startingHp());
			}
		}
		judgeLastSalvo();
		if (salvoPeak > 0 && (tick - lastHostileEchoTick) > 50 * 200) {
			enemyLaunched += salvoPeak;
			salvoPeak = 0;
		}
		if (firstContactTick < 0 && enemy.valid) {
			firstContactTick = tick;
		}
		if (!enemyRunsObserved && firstContactTick >= 0) {
			// A boat that pings all the time is a hunter, not a hider; one that stays silent is
			// more likely to slip away when shot at. Only a prior: what he actually does overrides it.
			double listened = (tick - firstContactTick) * 0.02;
			if (enemyPings >= 4) {
				enemyRuns = 0;
			} else if (listened > 60) {
				enemyRuns = 1;
			}
		}

		crippled = FINISH && !enemyDead && enemyHp <= 0.4 * config.startingHp();
		// A cripple is run down where he was last placed, for as long as that still means anything.
		boolean chasing = crippled && enemy.valid && enemy.fixAgeSeconds(tick) < 300
				&& Math.hypot(enemy.px(tick) - x, enemy.py(tick) - y) > 900;

		pingedLastTick = in.activeSonarCooldownTicks() == 0;
		if (pingedLastTick) {
			out.activeSonarPing();
		}

		double wantHeading, wantDepth = COMBAT_DEPTH, wantSpeed;
		urgent = false;
		boolean threatened = gatherThreats();
		boolean suspect = !threatened && tick < suspectUntil && enemy.valid;

		if (threatened || suspect) {
			// ── Evade: a weapon is in the water for us ──
			mode = "EVADE";
			if (suspect) {
				// Heard but not yet placed: assume it has just left the enemy's tubes.
				escape.clearThreats();
				escape.addThreat(enemy.px(tick), enemy.py(tick), Engagement.TORPEDO_FUEL, TORPEDO_SPEED);
			}
			if (tick - evadePlannedTick >= 100 || !evadeRouteValid) {
				boolean ok = escape.plan(x, y, heading, speed, hpRatio, 0.5, 5.0);
				adoptRoute();
				evadeRouteValid = true;
				evadePlannedTick = tick;
				if (!ok) {
					mode = "EVADE!";
				}
			}
			wantHeading = followRun();
			if (Double.isNaN(wantHeading)) {
				wantHeading = fallbackFlee();
			}
			wantSpeed = Helm.MAX_SPEED;
			wantDepth = Geo.clamp(z, -200, -55);
			urgent = true;
		} else if (objectiveIndex < objectives.size()) {
			// ── Mandatory navigation objectives ──
			mode = "OBJECTIVE";
			evadeRouteValid = false;
			StrategicWaypoint wp = objectives.get(objectiveIndex);
			if (Math.hypot(wp.x() - x, wp.y() - y) < Math.max(wp.arrivalRadius(), 150)) {
				objectiveIndex++;
			}
			wantHeading = navigate(wp.x(), wp.y());
			wantDepth = wp.preferredDepth();
			wantSpeed = wp.targetSpeed() > 0 ? wp.targetSpeed() : 9.0;
		} else if (enemyDead || !enemy.valid || (enemy.fixAgeSeconds(tick) > 75 && !chasing)) {
			// ── Search: nothing on the plot (or nothing left to shoot at) ──
			mode = enemyDead ? "DONE" : "SEARCH";
			evadeRouteValid = false;
			if (NEW_SEARCH) {
				boolean arrived = search.haveGoal && Math.hypot(search.goalX - x, search.goalY - y) < 350;
				if (tick - searchPlannedTick >= 50 * 15 && (tick > searchUntil || !search.haveGoal || arrived)) {
					boolean wary = enemy.valid && !enemyDead && !crippled && enemyLaunched < config.torpedoCount();
					// Where he was last seen is where he would shoot from. Stay out of it at first; if
					// he does not show himself again, go in and look.
					double keepOut = wary ? 3800 * Geo.clamp(1.0 - (enemy.fixAgeSeconds(tick) - 200) / 240.0, 0, 1) : 0;
					search.chooseGoal(tick, x, y, SEARCH_DEPTH, enemy.x, enemy.y, keepOut);
					searchUntil = tick + 50 * 240;
					searchPlannedTick = tick;
				}
				wantHeading = search.haveGoal ? navigate(search.goalX, search.goalY) : heading;
			} else {
				if (tick > searchUntil || !lookout.haveGoal
						|| Math.hypot(lookout.goalX - x, lookout.goalY - y) < 350) {
					boolean hint = enemy.valid && !enemyDead;
					boolean wary = hint && !crippled && enemyLaunched < config.torpedoCount();
					lookout.chooseGoal(tick, x, y, enemy.x, enemy.y, hint, wary ? 4300 : 0);
					searchUntil = tick + 50 * 150;
				}
				wantHeading = lookout.haveGoal ? navigate(lookout.goalX, lookout.goalY) : heading;
			}
			wantSpeed = enemyDead ? 4.0 : 12.0;
			if (!enemyDead && tick - enemyPingTick < 50 * 60 && enemyPings < 6) {
				// A quiet enemy we cannot see has just pinged: he is lining up a shot. Do not wait for it.
				mode = "ALARM";
				wantHeading = clearHeading(enemyPingBearing + Math.PI, 900);
				wantSpeed = Helm.MAX_SPEED;
			}
			// Shallow water sees over ridges that would hide the enemy from a deep boat.
			wantDepth = SEARCH_DEPTH;
		} else {
			// ── Engage ──
			evadeRouteValid = false;
			double ex = enemy.px(tick), ey = enemy.py(tick);
			double range = Math.hypot(ex - x, ey - y);
			double bearing = Geo.bearing(x, y, ex, ey);
			boolean enemyDry = enemyLaunched >= config.torpedoCount();
			boolean dry = torpedoes == 0;
			if (tick - assessedTick >= 50) {
				assessShot(ex, ey, bearing);
				assessedTick = tick;
			}
			// Out of sight is not out of danger: while he cannot be seen he may have closed, and he
			// may have fired. Assess as if he had come straight for us since the last echo.
			double blind = enemy.fixAgeSeconds(tick);
			boolean unseen = blind > 8.0;
			if (tick - escapeCheckedTick >= 150) {
				double creep = unseen ? Math.min((crippled ? 3.0 : 7.0) * blind, range * 0.5) : 0;
				assessEscape(ex - Math.sin(bearing) * creep, ey - Math.cos(bearing) * creep, bearing, range - creep,
						enemyDry, unseen ? 14.0 : 7.0);
				escapeCheckedTick = tick;
			}
			if (tick > sideUntil) {
				// Keep him on the side he is already on, unless the sea room says otherwise.
				double right = chart.freeRun(x, y, bearing + Math.toRadians(110), 2500);
				double left = chart.freeRun(x, y, bearing - Math.toRadians(110), 2500);
				int natural = Geo.diff(heading, bearing) < 0 ? 1 : -1;
				if (Math.abs(right - left) > 900) {
					side = right > left ? 1 : -1;
				} else {
					side = natural;
				}
				sideUntil = tick + 50 * 30;
			}
			if (!escapable) {
				// He could hit us from where he is: get out along the route that fails least.
				mode = "OPEN";
				wantHeading = followRun();
				if (Double.isNaN(wantHeading)) {
					wantHeading = clearHeading(bearing + Math.PI, 800);
				}
				wantSpeed = 13.5;
			} else if (dry) {
				// Nothing left to shoot with: stay alive, stay away.
				mode = "DRY";
				wantHeading = range < 6500 ? clearHeading(bearing + Math.PI, 900)
						: clearHeading(bearing + side * Math.toRadians(90), 900);
				wantSpeed = range < 5000 ? 11.0 : 6.0;
			} else if (enemyDry) {
				// He has nothing left: walk up and finish it.
				mode = "KILL";
				wantHeading = range > 1500 ? navigate(ex, ey) : clearHeading(bearing + side * Math.toRadians(70), 500);
				wantSpeed = 12.0;
			} else if (crippled) {
				// He can no longer run from us or from a weapon: go and end it.
				mode = "FINISH";
				boolean near = !unseen && range < 2200;
				wantHeading = near ? clearHeading(bearing + side * Math.toRadians(80), 600) : navigate(ex, ey);
				wantSpeed = near ? 10.0 : Helm.MAX_SPEED;
			} else if (!comfortable && enemyRuns != 1) {
				mode = "HOLD";
				wantHeading = clearHeading(bearing + side * Math.toRadians(115), 900);
				wantSpeed = 12.0;
			} else if (range > 5200 && !unseen) {
				mode = "CLOSE";
				wantHeading = navigate(ex, ey);
				wantSpeed = 11.0;
			} else {
				mode = "STALK";
				wantHeading = clearHeading(bearing + side * Math.toRadians(unseen ? 90 : 62), 900);
				wantSpeed = 12.0;
			}
			considerFiring(out, ex, ey, range, bearing, enemyDry);
		}

		if (Double.isNaN(wantHeading)) {
			wantHeading = heading;
			wantSpeed = Math.min(wantSpeed, 3.0);
		}
		continueSalvo(out);
		helm.drive(in, out, wantHeading, wantDepth, wantSpeed, false, urgent);
		publish(out, wantHeading, wantDepth);
	}

	// ── Sensing ──────────────────────────────────────────────────────

	private void hearExplosions(SubmarineInput in) {
		for (ExplosionEvent e : in.explosionEvents()) {
			if (!e.ownTorpedo()) {
				continue;
			}
			ownDetonations++;
			if (enemyDead || e.rangeMetres() < 90) {
				continue;
			}
			if (e.submarineHit()) {
				// The fuse fired: the hull was at fuse distance.
				ownHits++;
				enemyHp -= runningWeaponDamage();
				if (FINISH && enemyHp > 0 && (!enemy.valid || enemy.fixAgeSeconds(tick) > 4.0)) {
					// And the hull is where the weapon went off, which is more than we knew.
					enemy.placeAt(tick, x + Math.sin(e.bearing()) * e.rangeMetres(), y + Math.cos(e.bearing()) * e.rangeMetres(),
							500);
					hitPlaced = true;
				}
			} else if (enemy.valid && enemy.fixAgeSeconds(tick) < 20) {
				// Set off by its own command. Beside the enemy that means it was passing him close.
				double bx = x + Math.sin(e.bearing()) * e.rangeMetres(), by = y + Math.cos(e.bearing()) * e.rangeMetres();
				double miss = Math.hypot(bx - enemy.px(tick), by - enemy.py(tick));
				if (miss < 70 + 0.03 * enemy.lastFixRange + 16 * enemy.fixAgeSeconds(tick)) {
					ownHits++;
					enemyHp -= Math.min(400.0, runningWeaponDamage());
				}
			}
			if (enemyHp <= 0) {
				enemyDead = true;
				enemyDeadTick = tick;
			}
		}
		if (enemyDead && enemy.valid && enemy.hasVelocity() && enemy.speed() > 4.0
				&& tick - enemyDeadTick > 50 * 60 && enemy.fixAgeSeconds(tick) < 6) {
			// A wreck does not make way: we miscounted.
			enemyDead = false;
			enemyHp = 300;
		}
	}

	/** The least a fuse hit by any weapon of ours still in the water can have done. */
	private double runningWeaponDamage() {
		double least = Double.MAX_VALUE;
		for (int i = 0; i < Math.min(launches, launchTicks.length); i++) {
			if ((tick - launchTicks[i]) * 0.02 < OWN_WEAPON_LIFE + 5) {
				least = Math.min(least, 1200.0 * Geo.sq(1.0 - launchFuses[i] / 50.0));
			}
		}
		return least == Double.MAX_VALUE ? 1200.0 * Geo.sq(1.0 - lastFuse / 50.0) : least;
	}

	/** Upper bound on how many of our own weapons can still be running. */
	private int ownWeaponsRunning() {
		int recent = 0;
		for (int i = 0; i < Math.min(launches, launchTicks.length); i++) {
			if ((tick - launchTicks[i]) * 0.02 < OWN_WEAPON_LIFE) {
				recent++;
			}
		}
		int old = Math.max(0, launches - recent);
		return Math.max(0, recent - Math.max(0, ownDetonations - old));
	}

	private void readActiveReturns(SubmarineInput in) {
		List<SonarContact> returns = in.activeSonarReturns();
		if (returns.isEmpty()) {
			return;
		}
		// Which echo is the submarine? The engine reports a mature solution only for a hull.
		SonarContact sub = null;
		for (SonarContact c : returns) {
			if (c.range() > 0 && c.solutionQuality() > 0.3) {
				if (sub == null || c.signalExcess() > sub.signalExcess()) {
					sub = c;
				}
			}
		}
		if (sub == null && enemy.valid) {
			// Fall back on position: the echo nearest to where the track says the enemy is.
			double bestD = 400 + 16 * enemy.fixAgeSeconds(tick);
			for (SonarContact c : returns) {
				if (!(c.range() > 0)) {
					continue;
				}
				double d = Math.hypot(echoX(c) - enemy.px(tick), echoY(c) - enemy.py(tick));
				if (d < bestD && c.estimatedSpeed() < 17.5) {
					bestD = d;
					sub = c;
				}
			}
		}
		if (sub != null) {
			enemy.addFix(tick, echoX(sub), echoY(sub), sub.estimatedDepth(), sub.range());
			gotEnemyEcho = true;
		}
		plot.beginPing();
		int ownUnplotted = ownWeaponsRunning() - plot.ownPlotted();
		int weapons = 0;
		for (SonarContact c : returns) {
			if (c == sub || !(c.range() > 0)) {
				continue;
			}
			weapons++;
			plot.observe(tick, x, y, echoX(c), echoY(c), c.estimatedDepth(), enemy.px(tick), enemy.py(tick),
					enemy.valid, ownUnplotted);
		}
		// Count the enemy's magazine down. Only weapons that cannot be ours are counted, and each
		// salvo by the most seen in one ping, so the count can run low but never high.
		int hostile = Math.max(0, weapons - ownWeaponsRunning());
		if (hostile > 0) {
			salvoPeak = Math.max(salvoPeak, hostile);
			lastHostileEchoTick = tick;
		}
	}

	private double groundRange(SonarContact c) {
		double dz = Double.isFinite(c.estimatedDepth()) ? c.estimatedDepth() - z : 0;
		return Math.sqrt(Math.max(0, c.range() * c.range() - dz * dz));
	}

	private double echoX(SonarContact c) {
		return x + Math.sin(c.bearing()) * groundRange(c);
	}

	private double echoY(SonarContact c) {
		return y + Math.cos(c.bearing()) * groundRange(c);
	}

	private void readPassive(SubmarineInput in) {
		int torps = 0;
		double loudest = -1;
		double loudestBearing = 0;
		for (SonarContact c : in.sonarContacts()) {
			// Torpedoes are heard without any range solution at all.
			boolean weapon = c.range() == 0 && c.rangeUncertainty() == 0;
			if (!weapon && c.signalExcess() > 85 && tick - enemyPingTick > 100) {
				enemyPings++; // nothing but an active ping is that loud
				enemyPingTick = tick;
				enemyPingBearing = c.bearing();
			}
			if (weapon) {
				torps++;
				if (c.signalExcess() > loudest) {
					loudest = c.signalExcess();
					loudestBearing = c.bearing();
				}
			}
		}
		if (torps > ownWeaponsRunning()) {
			// More weapons audible than we have running: one of them is not ours.
			suspectUntil = tick + 50 * 8;
			suspectBearing = loudestBearing;
		}
	}

	/** Loads every weapon that is coming our way into the escape planner. */
	private boolean gatherThreats() {
		escape.clearThreats();
		boolean any = false;
		for (WeaponPlot.Weapon w : plot.weapons) {
			if (!plot.isThreat(w, tick, x, y, enemy.px(tick), enemy.py(tick), enemy.valid)) {
				continue;
			}
			escape.addThreat(w.px(tick), w.py(tick), Math.max(w.fuelLeft(tick), 0), TORPEDO_SPEED);
			any = true;
		}
		return any;
	}

	// ── Assessment ───────────────────────────────────────────────────

	/** Could we still get away if he fired from where he is now? */
	private void assessEscape(double ex, double ey, double bearing, double range, boolean enemyDry, double delay) {
		if (enemyDry) {
			escapable = comfortable = true;
			return;
		}
		// With some margin: as if he were a few hundred metres closer and his weapon a little faster.
		double closer = Math.min(600, range * 0.25);
		escape.clearThreats();
		escape.addThreat(ex - Math.sin(bearing) * closer, ey - Math.cos(bearing) * closer, Engagement.TORPEDO_FUEL,
				23.6);
		comfortable = escape.plan(x, y, heading, speed, hpRatio, delay, 14.0);
		if (comfortable) {
			escapable = true;
			return;
		}
		escape.clearThreats();
		escape.addThreat(ex, ey, Engagement.TORPEDO_FUEL, 23.2);
		escapable = escape.plan(x, y, heading, speed, hpRatio, 5.0, 8.0);
		if (!escapable) {
			adoptRoute();
		}
	}

	/** Could he get away if we fired now? */
	private void assessShot(double ex, double ey, double bearing) {
		canKill = straightHit = nearMiss = false;
		if (enemy.steadyFixes < 2) {
			return;
		}
		double eh = enemy.speed() > 1.0 ? enemy.heading() : Geo.norm(bearing + Math.PI);
		double ehp = Geo.clamp(enemyHp / config.startingHp(), 0.05, 1);
		canKill = sim.run(x, y, heading, speed + 3, ex, ey, eh, enemy.speed(), 0, ehp, true, 2.5,
				Engagement.TORPEDO_FUEL - 14);
		nearMiss = !canKill && sim.closest < 450;
		straightHit = canKill || (sim.run(x, y, heading, speed + 3, ex, ey, eh, enemy.speed(), 0, ehp, false, 0,
				Engagement.TORPEDO_FUEL - 14) && sim.hitTime < 185);
	}

	/** Watches what the enemy does after we shoot, to learn whether he is the kind that runs. */
	private void judgeLastSalvo() {
		if (salvoJudged) {
			return;
		}
		double since = (tick - lastLaunchTick) * 0.02;
		if (enemy.valid && enemy.hasVelocity() && enemy.fixAgeSeconds(tick) < 6 && enemy.speed() > 12.0
				&& since > 15 && since < 200 && openingRate() > 7.0) {
			enemyRuns = 1;
			enemyRunsObserved = true;
			salvoJudged = true;
		} else if (ownHits > hitsAtLastSalvo) {
			if (!enemyRunsObserved) {
				enemyRuns = -1;
				enemyRunsObserved = true;
			}
			salvoJudged = true;
		} else if (since > 260) {
			salvoJudged = true;
		}
	}

	/** Speed at which the enemy's own motion carries him away from us (negative: he is coming). */
	private double openingRate() {
		double b = Geo.bearing(x, y, enemy.px(tick), enemy.py(tick));
		return enemy.vx * Math.sin(b) + enemy.vy * Math.cos(b);
	}

	// ── Weapons ──────────────────────────────────────────────────────

	private void considerFiring(SubmarineOutput out, double ex, double ey, double range, double bearing,
			boolean enemyDry) {
		if (torpedoes <= 0 || salvoLeft > 0 || enemyDead || enemy.fixAgeSeconds(tick) > 6.0 || range < 450) {
			return;
		}
		boolean cornered = !escapable && !enemyDry && torpedoes > 2 && (enemyRuns == 1 || enemyLaunched + salvoPeak > 0);
		boolean busy = ownWeaponsRunning() > 0 && (tick - lastLaunchTick) < 50 * (crippled ? 60 : 240);
		if ((tick - lastLaunchTick) < 50 * 20 || (busy && !cornered)
				|| (cornered && (tick - lastLaunchTick) < 50 * 90)) {
			return; // let the weapons already running do their work first
		}
		// Closing rate: positive when the enemy comes toward us.
		double closing = -(enemy.vx * Math.sin(bearing) + enemy.vy * Math.cos(bearing));
		boolean fire;
		cornerShot = false;
		if (canKill) {
			fire = true; // he cannot outrun it
		} else if (!escapable && !enemyDry && torpedoes > 2 && (enemyRuns == 1 || enemyLaunched + salvoPeak > 0)) {
			// He is where we could not run out his shot. A weapon in the water makes him break
			// off and run instead: one torpedo spent to turn the tables.
			fire = true;
			cornerShot = true;
		} else if (enemyDry) {
			fire = range < 1100; // no hurry: get close enough that it is certain
		} else if (enemyRuns == 1) {
			// He runs. Spend only what we can afford on shots that need him to make a mistake.
			fire = nearMiss && straightHit && torpedoes > 4;
		} else if (enemyRuns == -1) {
			fire = straightHit;
		} else {
			fire = straightHit && enemy.hasVelocity() && (closing > 2.5 || range < 3600);
		}
		if (!fire || !launchPathClear(ex, ey)) {
			return;
		}
		out.publishFiringSolution(new FiringSolution(ex, ey, enemy.heading(), enemy.speed(), canKill ? 1.0 : 0.6));
		salvoLeft = Math.min((cornerShot && enemyRuns == 1) || (crippled && torpedoes < 5) ? 1 : 2, torpedoes);
		nextShotTick = tick;
		hitsAtLastSalvo = ownHits;
		salvoJudged = false;
	}

	private void continueSalvo(SubmarineOutput out) {
		if (salvoLeft <= 0 || tick < nextShotTick || !enemy.valid) {
			return;
		}
		if (torpedoes <= 0 || enemyDead) {
			salvoLeft = 0;
			return;
		}
		double ex = enemy.px(tick), ey = enemy.py(tick);
		double fuse = chooseFuse();
		double briefingError = 120 + 0.04 * enemy.lastFixRange + 14 * enemy.fixAgeSeconds(tick);
		double ehp = Geo.clamp(enemyHp / config.startingHp(), 0.05, 1.0);
		String mission = "F1," + num(ex) + ',' + num(ey) + ',' + num(enemy.z) + ',' + num(enemy.vx) + ',' + num(enemy.vy)
				+ ',' + num(x) + ',' + num(y) + ',' + num(speed * Math.sin(heading)) + ',' + num(speed * Math.cos(heading))
				+ ',' + tick + ',' + num(fuse) + ',' + num(briefingError) + ',' + num(ehp) + ',' + torpedoDoctrine();
		out.launchTorpedo(new TorpedoLaunchCommand(Geo.bearing(x, y, ex, ey), 0, fuse, mission));
		plot.noteOwnLaunch(tick, x, y);
		launchTicks[launches % launchTicks.length] = tick;
		launchFuses[launches % launchTicks.length] = fuse;
		launches++;
		lastFuse = fuse;
		lastLaunchTick = tick;
		salvoLeft--;
		nextShotTick = tick + 50 * 6;
	}

	/** How the weapon should spend its fuel: 0 = sprint only when that catches a runner, 1 = always sprint. */
	private int torpedoDoctrine() {
		return DOCTRINE >= 0 ? DOCTRINE : (enemyRuns == 1 ? 0 : 2);
	}

	private static final int DOCTRINE = -1;

	/** A number with two decimals, without the formatter the league does not allow. */
	static String num(double v) {
		if (!Double.isFinite(v)) {
			return "0";
		}
		long scaled = Math.round(Math.abs(v) * 100.0);
		String frac = Long.toString(scaled % 100);
		return (v < 0 && scaled != 0 ? "-" : "") + (scaled / 100) + '.' + (frac.length() < 2 ? "0" + frac : frac);
	}

	/**
	 * Largest proximity fuse that still does the job: big enough to kill with this hit if the enemy
	 * is already hurt, otherwise as tight as it goes. Never so big that the weapon would
	 * go off beside our own bow when its safety lapses five seconds after leaving the tube.
	 */
	private double chooseFuse() {
		double hp = Math.max(enemyHp, 30.0);
		double single = 50.0 * (1.0 - Math.sqrt(hp / 1200.0));
		// A target this hit would not finish gets the tightest fuse there is: a weapon that goes
		// off against the hull does nearly twice the harm, and one that would pass wide sets
		// itself off as it passes.
		double fuse = single >= 12.0 ? single - 0.6 : config.minFuseRadius();
		if (!TIGHT_FUSE) {
			fuse = (single >= 12.0 ? single : 50.0 * (1.0 - Math.sqrt(hp / 2400.0))) - 0.6;
		}
		// Distance the weapon opens on us in five seconds (it leaves 3 m/s faster and accelerates to 23).
		double v0 = Math.max(speed, 0) + 3.0;
		double a0 = 0.5 * Math.log((23.0 + v0) / Math.max(23.0 - v0, 0.01));
		double run = 133.3 * Math.log(Math.cosh(a0 + 0.8625) / Math.cosh(a0));
		double separation = run - 5.0 * Math.min(Helm.MAX_SPEED, Math.max(speed, 0) + 1.2);
		fuse = Math.min(fuse, separation - 8.5);
		return Geo.clamp(fuse, config.minFuseRadius(), config.maxFuseRadius());
	}

	/**
	 * True if a weapon can get from the tubes to the point: it leaves along the bow, comes round
	 * onto the target on a wide arc and then runs straight, and none of that may cross land.
	 */
	private boolean launchPathClear(double tx, double ty) {
		double px = x, py = y, h = heading;
		double step = 30.0;
		for (int i = 0; i < 60; i++) {
			double want = Geo.bearing(px, py, tx, ty);
			double err = Geo.diff(h, want);
			if (i >= 4) {
				// 30 m of run on a 190 m turning circle
				h += Geo.clamp(err, -step / 190.0, step / 190.0);
			}
			px += Math.sin(h) * step;
			py += Math.cos(h) * step;
			if (terrain.elevationAt(px, py) > -18 || area.distanceToBoundary(px, py) < 80) {
				return false;
			}
			if (i >= 4 && Math.abs(err) < 0.05) {
				break;
			}
		}
		double dx = tx - px, dy = ty - py;
		double dist = Math.hypot(dx, dy);
		int steps = Math.max(1, (int) (dist / 40));
		for (int i = 1; i < steps; i++) {
			double t = (double) i / steps;
			if (terrain.elevationAt(px + dx * t, py + dy * t) > -18) {
				return false;
			}
		}
		return true;
	}

	// ── Movement helpers ─────────────────────────────────────────────

	private double navigate(double gx, double gy) {
		return nav.headingTo(tick, x, y, gx, gy);
	}

	/** The heading closest to {@code preferred} with at least {@code run} metres of open water. */
	private double clearHeading(double preferred, double run) {
		if (!chart.passable(x, y) && area.distanceToBoundary(x, y) < SeaChart.BOUNDARY_BLOCK + 60) {
			// In the margin along the edge of the area nothing looks open: come back in.
			return Geo.bearing(x, y, 0, 0);
		}
		for (int i = 0; i <= 12; i++) {
			double off = Math.toRadians(15) * i;
			if (chart.freeRun(x, y, preferred + off * side, run) >= run) {
				return Geo.norm(preferred + off * side);
			}
			if (i > 0 && chart.freeRun(x, y, preferred - off * side, run) >= run) {
				return Geo.norm(preferred - off * side);
			}
		}
		return Geo.norm(preferred);
	}

	/** Takes over the escape planner's route as the one to run. */
	private void adoptRoute() {
		runLength = Math.min(escape.routeLength, runX.length);
		System.arraycopy(escape.routeX, 0, runX, 0, runLength);
		System.arraycopy(escape.routeY, 0, runY, 0, runLength);
		runIndex = 0;
	}

	/** Heading along the adopted route, or NaN if there is none (left). */
	private double followRun() {
		while (runIndex < runLength - 1 && Math.hypot(runX[runIndex] - x, runY[runIndex] - y) < 260) {
			runIndex++;
		}
		if (runIndex >= runLength) {
			return Double.NaN;
		}
		if (runIndex == runLength - 1 && Math.hypot(runX[runIndex] - x, runY[runIndex] - y) < 150) {
			return Double.NaN;
		}
		return Geo.bearing(x, y, runX[runIndex], runY[runIndex]);
	}

	/** No route: run directly away from the nearest weapon (or the enemy), sea room permitting. */
	private double fallbackFlee() {
		double away = heading;
		double best = Double.MAX_VALUE;
		for (WeaponPlot.Weapon w : plot.weapons) {
			if (!w.live) {
				continue;
			}
			double d = Math.hypot(w.px(tick) - x, w.py(tick) - y);
			if (d < best) {
				best = d;
				away = Geo.bearing(w.px(tick), w.py(tick), x, y);
			}
		}
		if (best == Double.MAX_VALUE && enemy.valid) {
			away = Geo.bearing(enemy.px(tick), enemy.py(tick), x, y);
		} else if (best == Double.MAX_VALUE) {
			away = Geo.norm(suspectBearing + Math.PI);
		}
		return clearHeading(away, 700);
	}

	// ── Telemetry ────────────────────────────────────────────────────

	private void publish(SubmarineOutput out, double wantHeading, double wantDepth) {
		if (enemy.valid) {
			double age = enemy.fixAgeSeconds(tick);
			double alive = enemyDead ? 0.05 : Geo.clamp(1.0 - age / 120.0, 0.05, 1.0);
			out.publishContactEstimate(new ContactEstimate(enemy.px(tick), enemy.py(tick), alive * 0.9, alive,
					40 + 0.03 * enemy.lastFixRange + 15 * age, enemy.heading(), enemy.speed(), "track"));
		}
		for (WeaponPlot.Weapon w : plot.weapons) {
			if (w.live && !w.own) {
				out.publishContactEstimate(
						new ContactEstimate(w.px(tick), w.py(tick), 0.8, 1.0, 60, Double.NaN, 22, "torpedo"));
			}
		}
		if (mode.startsWith("EVADE") || mode.equals("OPEN")) {
			for (int i = runIndex; i < runLength; i++) {
				out.publishWaypoint(new Waypoint(runX[i], runY[i], wantDepth, i == runIndex));
			}
		} else {
			out.publishWaypoint(new Waypoint(x + Math.sin(wantHeading) * 400, y + Math.cos(wantHeading) * 400,
					Math.max(wantDepth, helm.floorCeilingZ), true));
		}
		if (enemy.valid) {
			out.publishStrategicWaypoint(new Waypoint(enemy.px(tick), enemy.py(tick), enemy.z, true),
					mode.startsWith("EVADE") ? Purpose.EVADE : Purpose.INTERCEPT);
		}
		if ((tick & 7) == 0) {
			double range = enemy.valid ? Math.hypot(enemy.px(tick) - x, enemy.py(tick) - y) : -1;
			out.setStatus(mode + " R" + Math.round(range) + ' ' + (escapable ? "s" : "-") + (comfortable ? "m" : "-")
					+ (canKill ? "K" : (straightHit ? "k" : "-")) + (nearMiss ? "n" : "") + " e" + (enemyLaunched + salvoPeak)
					+ " h" + ownHits + " r" + enemyRuns  + (helm.terrainAlarm ? " TERR" : ""));
		}
	}
}
