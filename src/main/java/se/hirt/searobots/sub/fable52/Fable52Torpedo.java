package se.hirt.searobots.sub.fable52;

import se.hirt.searobots.api.BattleArea;
import se.hirt.searobots.api.SonarContact;
import se.hirt.searobots.api.TerrainMap;
import se.hirt.searobots.api.TorpedoController;
import se.hirt.searobots.api.TorpedoInput;
import se.hirt.searobots.api.TorpedoLaunchContext;
import se.hirt.searobots.api.TorpedoOutput;
import se.hirt.searobots.api.Vec3;

import java.util.List;

/**
 * Torpedo guidance.
 * <p>
 * The weapon is told where the target was and how it was moving at launch. From then on it is on
 * its own: it pings once a second, keeps a short history of the echoes it believes are the target,
 * fits a straight track through them and steers for the point where that track and its own run
 * meet.
 * <p>
 * The launching submarine echoes too, and a torpedo cannot tell friend from foe by sound. The
 * weapon therefore follows <i>both</i> hulls, each in its own track, and an echo only counts as the
 * target if it lies where the target could plausibly have gone and is not better explained by the
 * launcher. When in doubt the echo is ignored: a wasted torpedo is cheap, one that turns on its own
 * boat is not. For the same reason it first runs straight out of the tube until it is well clear.
 * <p>
 * Like the submarine, the weapon turns sluggishly (its turn rate takes about ten seconds to build),
 * so steering uses the same response-model approach as the helm rather than chasing the bearing.
 */
public class Fable52Torpedo implements TorpedoController {

	private static final double YAW_TAU = 10.0;
	/** Lift coefficient at the fin stall angle (30 degrees). */
	private static final double CL_PEAK = Math.PI;
	private static final int HISTORY = 40;
	private static final double SUB_TOP_SPEED = 15.5;

	private TerrainMap terrain;
	private BattleArea area;
	private long launchTick = -1;
	private long missionTick;
	private double launchHeading;
	private double fuse = 18.0;

	// Target track
	private boolean haveTarget;
	private double tx, ty, tz, tvx, tvy;
	private long targetTick; // tick the estimate (tx, ty) refers to
	private long lastFixTick = -1;
	private double lastFixX, lastFixY;
	private int fixes;
	private final double[] hx = new double[HISTORY];
	private final double[] hy = new double[HISTORY];
	private final long[] ht = new long[HISTORY];
	private final double[] hr = new double[HISTORY];
	private final double[] hz = new double[HISTORY];
	/** Rate at which the target changes depth (m/s, positive up). */
	private double tvz;
	/** Last heading the target was seen to make way on (NaN: never seen moving). */
	private double hullHeading = Double.NaN;
	private int hCount, hHead;
	/** How well the briefed position can be trusted before the first own fix (metres). */
	private double briefingError = 250.0;

	// Launcher track
	private double ox, oy, ovx, ovy;
	private long ownerTick;
	private long ownerFixTick = -1;

	private boolean clear;
	/** No echo of the target for so long that the track is only a place to start looking. */
	private boolean lost;
	private static final double COAST_SECONDS = 25.0;
	private long avoidTick = -1000;
	private double avoidOffset;

	// Energy management: the motor burns fuel by the second whenever it is on, at any power, and
	// not at all when it is off. A weapon that sprints only when the sprint will get there, and
	// otherwise pulses and glides, stays dangerous for twice as long.
	private final Engagement sim = new Engagement();
	private boolean sprint = true;
	private boolean burning = true;
	private long energyTick = -1000;
	private double targetHp = 1.0;
	/** 0: sprint only when it catches a runner; 1: always sprint; 2: sprint also at a target that is not running. */
	private int doctrine;
	private double sprintSlack = 300.0;
	private static final int REATTACK = 1;
	private static final boolean COMMAND_DET = true;

	@Override
	public void onLaunch(TorpedoLaunchContext context) {
		terrain = context.terrain();
		area = context.config() != null ? context.config().battleArea() : null;
		Vec3 p = context.launchPosition();
		launchHeading = context.launchHeading();
		ox = p.x();
		oy = p.y();
		String data = context.missionData();
		if (data == null) {
			return;
		}
		String[] f = data.split(",");
		try {
			if (f.length >= 6 && f[0].equals("F1")) {
				tx = Double.parseDouble(f[1]);
				ty = Double.parseDouble(f[2]);
				tz = Double.parseDouble(f[3]);
				tvx = Double.parseDouble(f[4]);
				tvy = Double.parseDouble(f[5]);
				haveTarget = Double.isFinite(tx) && Double.isFinite(ty) && Double.isFinite(tz) && Double.isFinite(tvx)
						&& Double.isFinite(tvy);
				if (f.length >= 11) {
					ox = Double.parseDouble(f[6]);
					oy = Double.parseDouble(f[7]);
					ovx = Double.parseDouble(f[8]);
					ovy = Double.parseDouble(f[9]);
					missionTick = Long.parseLong(f[10]);
				}
				if (f.length >= 13) {
					fuse = Double.parseDouble(f[11]);
					briefingError = Double.parseDouble(f[12]);
				}
				if (f.length >= 15) {
					targetHp = Geo.clamp(Double.parseDouble(f[13]), 0.05, 1.0);
					doctrine = (int) Double.parseDouble(f[14]);
				}
			}
		} catch (NumberFormatException e) {
			haveTarget = false;
		}
		lastFixX = tx;
		lastFixY = ty;
	}

	@Override
	public void onTick(TorpedoInput in, TorpedoOutput out) {
		long tick = in.tick();
		if (launchTick < 0) {
			launchTick = tick;
			if (missionTick <= 0 || missionTick > tick) {
				missionTick = tick;
			}
			targetTick = missionTick;
			ownerTick = missionTick;
		}
		var pose = in.self();
		Vec3 pos = pose.position();
		double speed = Math.max(in.speed(), 1.0);
		double dt = in.deltaTimeSeconds();
		double sinceLaunch = (tick - launchTick) * dt;

		// ── Sense ──
		if (in.activeSonarCooldownTicks() == 0 && tick - launchTick > 25) {
			out.activeSonarPing();
		}
		if (!in.activeSonarReturns().isEmpty()) {
			absorbReturns(in.activeSonarReturns(), pos, tick, dt);
		}

		double oAge = (tick - ownerTick) * dt;
		double opx = ox + ovx * oAge, opy = oy + ovy * oAge;
		double ownerRange = Math.hypot(opx - pos.x(), opy - pos.y());

		if (!haveTarget) {
			out.setThrottle(1.0);
			out.setRudder(0);
			out.setSternPlanes(0);
			return;
		}

		// ── Where will the target be when we get there? ──
		// A track that has had no echo for a while is not carried on: the target may have done
		// anything since, and a weapon that follows a stale line ends up sprinting at empty water.
		double sinceFix = (tick - (lastFixTick < 0 ? missionTick : lastFixTick)) * dt;
		lost = sinceFix > (lastFixTick < 0 ? 60.0 : 30.0);
		double age = Math.min((tick - targetTick) * dt, COAST_SECONDS);
		double px = tx + tvx * age, py = ty + tvy * age;
		double rx = px - pos.x(), ry = py - pos.y();
		double range = Math.hypot(rx, ry);
		double lead = lost ? 0 : 1;
		double tGo = interceptTime(rx, ry, tvx * lead, tvy * lead, Math.max(speed, sprint ? 18.0 : 9.0));
		double ax = px + tvx * lead * tGo, ay = py + tvy * lead * tGo;
		// Depth is tracked like position: a boat that dives away is led, not followed.
		double pz = tz + tvz * Math.min(age, 5.0);
		double aimZ = pz + tvz * lead * Math.min(tGo, 20.0);
		if (area != null) {
			// The target cannot leave the battle area, and neither may the weapon.
			for (int i = 0; i < 6 && area.distanceToBoundary(ax, ay) < 150; i++) {
				ax = px + (ax - px) * 0.7;
				ay = py + (ay - py) * 0.7;
			}
			for (int i = 0; i < 8 && area.distanceToBoundary(ax, ay) < 150; i++) {
				ax *= 0.96;
				ay *= 0.96;
			}
		}

		// A spent weapon that cannot coast onto the target is only a hazard: get rid of it.
		if (in.fuelRemaining() <= 0 && speed < 14.0 && range > 120 && ownerRange > 90) {
			out.detonate();
			return;
		}
		if (COMMAND_DET && clear && !lost && fixes >= 3 && range < 160 && ownerRange > 200 && commandDetonate(in, pos, pose.heading(),
				pose.pitch(), speed, px, py, pz)) {
			out.detonate();
			return;
		}
		out.setThrottle(throttle(in, tick, pos, pose.heading(), speed, px, py, range, sinceLaunch, ownerRange));

		double wantHeading = Geo.bearing(pos.x(), pos.y(), ax, ay);

		if (lost && range < 350) {
			// Nothing where the track ended: circle there and keep pinging.
			wantHeading = Geo.norm(pose.heading() + 0.6);
		}
		// Land cannot be swum over: go round it.
		if (tick - avoidTick >= 10) {
			avoidTick = tick;
			avoidOffset = landFreeOffset(pos, wantHeading, px, py);
		}
		wantHeading = Geo.norm(wantHeading + avoidOffset);

		if (area != null && area.distanceToBoundary(pos.x(), pos.y()) < 260) {
			// Too close to the edge: come back in whatever the target does.
			double gx = area.distanceToBoundary(pos.x() + 10, pos.y()) - area.distanceToBoundary(pos.x() - 10, pos.y());
			double gy = area.distanceToBoundary(pos.x(), pos.y() + 10) - area.distanceToBoundary(pos.x(), pos.y() - 10);
			if (Math.hypot(gx, gy) > 1e-6) {
				double inward = Math.atan2(gx, gy);
				double off = Geo.wrap(wantHeading - inward);
				if (Math.abs(off) > Math.toRadians(70)) {
					wantHeading = Geo.norm(inward + Math.signum(off) * Math.toRadians(70));
				}
			}
		}

		// ── Keep clear of the launcher: its hull sets off the fuse just as well ──
		double safe = fuse + (sprint ? 55.0 : 200.0);
		if (!clear) {
			// Run straight out of the tube until there is room to turn.
			if (ownerRange > safe + 40 || sinceLaunch > 25) {
				clear = true;
			} else {
				wantHeading = launchHeading;
			}
		}
		if (clear && ownerRange < safe + 120 && (ownerFixTick >= 0 || sinceLaunch < 60)) {
			double toOwner = Geo.bearing(pos.x(), pos.y(), opx, opy);
			double off = Geo.diff(toOwner, wantHeading);
			double keepOff = Math.toRadians(ownerRange < safe ? 100 : 60);
			if (Math.abs(off) < keepOff) {
				wantHeading = Geo.norm(toOwner + (off >= 0 ? keepOff : -keepOff));
			}
		}

		// ── Depth ──
		double floorHere = terrain.elevationAt(pos.x(), pos.y());
		double sinH = Math.sin(pose.heading()), cosH = Math.cos(pose.heading());
		double floorAhead = floorHere;
		for (double d = 30; d <= Math.min(260, range + 30); d += 46) {
			floorAhead = Math.max(floorAhead, terrain.elevationAt(pos.x() + sinH * d, pos.y() + cosH * d));
		}
		double wantZ = aimZ;
		if (range > 600 + 6.0 * Math.max(0, -38 - aimZ)) {
			// Run in shallow: sound carries over the ridges up there, and there is less sea floor
			// to hit. Come down in good time, though, on a slope the weapon can fly out of.
			wantZ = Math.max(aimZ, -38);
		}
		double minZ = floorAhead + (range < 150 ? 4 : 14);
		wantZ = Math.min(Math.max(wantZ, minZ), -4);
		double wantPitch = Math.atan2(wantZ - pos.z(), Math.min(Math.max(range, 30.0), 260));
		if (pos.z() < minZ) {
			wantPitch = Math.max(wantPitch, Math.toRadians(25));
		}
		wantPitch = Geo.clamp(wantPitch, Math.toRadians(-40), Math.toRadians(40));

		// ── Steer ──
		double yawRate = in.velocity().angular().z();
		double pitchRate = in.velocity().angular().y();
		double inertia = 3200.0 * (1 + 0.4 * speed * speed);
		double kYaw = 51.25 * speed * speed / inertia; // steady yaw rate per unit lift coefficient
		double wMax = kYaw * CL_PEAK;
		double err = Geo.diff(pose.heading(), wantHeading);
		double wDes = Math.min(stopRate(Math.abs(err), wMax * 0.85, YAW_TAU), Math.abs(err) / 1.5);
		wDes = Math.min(wDes, wMax) * Math.signum(err);
		double wCmd = yawRate + (YAW_TAU / 1.2) * (wDes - yawRate);
		out.setRudder(finFor(Geo.clamp(wCmd / kYaw, -CL_PEAK, CL_PEAK)));

		double pitchInertia = 4800.0 + 1280.0 * speed * speed;
		double kPitch = 51.25 * speed * speed / pitchInertia;
		double pitchTau = Geo.clamp(pitchInertia / (15.0 * speed), 1.2, 6.0);
		double pErr = wantPitch - pose.pitch();
		double qDes = Geo.clamp(pErr / 1.2, -kPitch * CL_PEAK, kPitch * CL_PEAK);
		double qCmd = pitchRate + (pitchTau / 0.8) * (qDes - pitchRate);
		out.setSternPlanes(finFor(Geo.clamp(qCmd / kPitch, -CL_PEAK, CL_PEAK)));

		out.publishTarget(ax, ay, aimZ);
		out.publishDiagnostics(px, py, pz, Double.isNaN(hullHeading) ? 0 : Geo.norm(hullHeading), Math.hypot(tvx, tvy), ax, ay, aimZ,
				!clear ? "RUNOUT" : (lost ? "LOST" : (fixes == 0 ? "BLIND" : (range < 400 ? "TERMINAL" : (sprint ? "HOMING" : "ECON")))));
	}

	/**
	 * Motor on or off. The motor burns fuel by the second whenever it is on, and none when it is
	 * off, so the fuel is spent where it decides something: on a sprint that ends in a hit even if
	 * the target turns away and runs flat out. Until the target is that close the weapon creeps
	 * toward it, pulsing and gliding on a sixth of the fuel, and stays dangerous for many minutes:
	 * the target cannot come near it, cannot stop, and cannot be cornered.
	 */
	private double throttle(TorpedoInput in, long tick, Vec3 pos, double heading, double speed, double px, double py,
			double range, double sinceLaunch, double ownerRange) {
		double fuel = in.fuelRemaining();
		if (sinceLaunch < 30.0 || ownerRange < 800 || fuel <= 0) {
			sprint = true;
			return 1.0;
		}
		if (lost) {
			// Nothing to sprint at: look for the target on as little fuel as possible.
			sprint = false;
			if (speed < 6.5) {
				burning = true;
			} else if (speed > 10.0) {
				burning = false;
			}
			return burning ? 1.0 : 0.0;
		}
		if (doctrine == 1 || range < 700) {
			sprint = true;
			return 1.0;
		}
		double tSpeed = Math.hypot(tvx, tvy);
		double los = Math.atan2(px - pos.x(), py - pos.y());
		// Rate at which the target opens the range by its own motion.
		double away = tvx * Math.sin(los) + tvy * Math.cos(los);
		if (tick - energyTick >= 25) {
			energyTick = tick;
			double th = tSpeed > 1.0 ? Math.atan2(tvx, tvy) : los;
			boolean kill = sim.run(pos.x(), pos.y(), heading, speed, px, py, th, tSpeed, 0, targetHp, true, 0.0,
					fuel - 6.0);
			double slack = sim.closest;
			// A target that is not running is closed fastest and cheapest now: every second of
			// sprint buys more range than it ever will again, and a quick hit is one he cannot answer.
			boolean meeting = sim.run(pos.x(), pos.y(), heading, speed, px, py, th, tSpeed, 0, targetHp, false, 0.0,
					fuel - 10.0);
			if (kill || slack < sprintSlack || (doctrine == 2 && meeting && away < 3.0)) {
				sprint = true;
			} else if (sprint && slack > 1.5 * sprintSlack + 100 && (doctrine != 2 || away > 6.0 || !meeting)) {
				sprint = false;
			}
			if (!sprint && fuel < 50 && meeting) {
				sprint = true; // nearly dry: take the shot that a target holding its course would not survive
			}
		}
		if (sprint) {
			burning = true;
			return 1.0;
		}
		// Running after a target that is opening the range at full speed gains nothing; follow it
		// cheaply instead. One that is not running is approached at a brisker cruise.
		double lo = away > 5.0 ? 6.5 : 10.0;
		double hi = away > 5.0 ? 10.0 : 15.0;
		if (speed < lo) {
			burning = true;
		} else if (speed > hi) {
			burning = false;
		}
		return burning ? 1.0 : 0.0;
	}

	// Submarine hull as the fuse sees it: an ellipsoid, semi-axes in metres.
	private static final double HULL_A = 38.0, HULL_B = 5.5, HULL_C = 4.5;
	private static final double BOW = 2.5;

	/**
	 * The proximity fuse is set as tight as it goes, so that a weapon that runs true goes off
	 * against the hull. One that is going to pass alongside instead must not sail on: it goes off
	 * by command at the moment the hull is as close as it is going to get.
	 */
	private boolean commandDetonate(TorpedoInput in, Vec3 pos, double heading, double pitch, double speed, double px,
			double py, double pz) {
		double cp = Math.cos(pitch), sp = Math.sin(pitch);
		double dx = Math.sin(heading) * cp, dy = Math.cos(heading) * cp;
		double bx = pos.x() + dx * BOW, by = pos.y() + dy * BOW, bz = pos.z() + sp * BOW;
		double d0 = hullDistance(bx - px, by - py, bz - pz);
		// The same a tenth of a second on, both hulls carried forward: closing or opening?
		double h = 0.1;
		double d1 = hullDistance(bx + dx * speed * h - (px + tvx * h), by + dy * speed * h - (py + tvy * h),
				bz + sp * speed * h - (pz + tvz * h));
		if (d0 >= 46) {
			return false;
		}
		// Close enough already to finish a target this weak: do not wait for better.
		double sure = 1200.0 * Geo.sq(1.0 - Math.min(50.0, d0 + 5.0) / 50.0);
		if (sure >= targetHp * 1000.0 + 40.0 && targetHp < 0.65) {
			return true;
		}
		if (d1 <= d0) {
			return false;
		}
		// Opening. With fuel to come round for another pass only a close one is worth the weapon;
		// without it, whatever harm can still be done is done now.
		double tSpeed = Math.min(Math.hypot(tvx, tvy), 15.5);
		double again = 35.0 + (tSpeed * 25.0 + 150.0) / (22.0 - tSpeed);
		double limit = REATTACK == 0 || in.fuelRemaining() < (REATTACK == 1 ? 20.0 : again) ? 42.0 : 20.0;
		return d0 < limit;
	}

	/** Distance from a point (relative to the hull centre, world axes) to the estimated hull surface. */
	private double hullDistance(double rx, double ry, double rz) {
		if (Double.isNaN(hullHeading)) {
			// Never seen it move, so no idea how it lies: only the midships section is certain.
			return Math.max(0, Math.sqrt(rx * rx + ry * ry + rz * rz) - HULL_C);
		}
		double sh = Math.sin(hullHeading), ch = Math.cos(hullHeading);
		double f = Math.abs(rx * sh + ry * ch), r = Math.abs(rx * ch - ry * sh), u = Math.abs(rz);
		double a2 = HULL_A * HULL_A, b2 = HULL_B * HULL_B, c2 = HULL_C * HULL_C;
		if (f * f / a2 + r * r / b2 + u * u / c2 <= 1.0) {
			return 0;
		}
		// Nearest point on the ellipsoid: root of the usual secular equation, by bisection.
		double lo = 0, hi = HULL_A * Math.sqrt(f * f + r * r + u * u) + 1.0;
		for (int i = 0; i < 40; i++) {
			double t = 0.5 * (lo + hi);
			double g = a2 * f * f / Geo.sq(t + a2) + b2 * r * r / Geo.sq(t + b2) + c2 * u * u / Geo.sq(t + c2);
			if (g > 1.0) {
				lo = t;
			} else {
				hi = t;
			}
		}
		double t = 0.5 * (lo + hi);
		double qf = a2 * f / (t + a2), qr = b2 * r / (t + b2), qu = c2 * u / (t + c2);
		return Math.sqrt(Geo.sq(f - qf) + Geo.sq(r - qr) + Geo.sq(u - qu));
	}

	/** Smallest change of heading that keeps the next few hundred metres clear of land and shoals. */
	private double landFreeOffset(Vec3 pos, double wanted, double px, double py) {
		double keep = avoidOffset;
		for (int i = 0; i <= 9; i++) {
			double off = Math.toRadians(16) * i;
			// Try the side already chosen first, so the weapon does not dither in front of an island.
			double first = keep < 0 ? -off : off;
			if (landFree(pos, wanted + first, px, py)) {
				return first;
			}
			if (i > 0 && landFree(pos, wanted - first, px, py)) {
				return -first;
			}
		}
		return 0;
	}

	private boolean landFree(Vec3 pos, double heading, double tgtX, double tgtY) {
		double sx = Math.sin(heading), sy = Math.cos(heading);
		// What lies beyond the target does not matter, and a target in the shallows is still a target.
		double reach = Math.min(330, Math.hypot(tgtX - pos.x(), tgtY - pos.y()) + 20);
		for (double d = 30; d <= reach; d += 30) {
			double px = pos.x() + sx * d, py = pos.y() + sy * d;
			boolean atTarget = Math.hypot(px - tgtX, py - tgtY) < 160;
			if (terrain.elevationAt(px, py) > (atTarget ? -4.5 : -16)) {
				return false;
			}
			if (area != null && area.distanceToBoundary(px, py) < 60) {
				return false;
			}
		}
		return true;
	}

	/** Fin command (-1..1) that produces the wanted lift coefficient. */
	private static double finFor(double cl) {
		return Math.asin(Geo.clamp(cl / (2 * Math.PI), -0.5, 0.5)) / (Math.PI / 4);
	}

	/** Turn rate from which the turn can still be stopped within {@code angle}. */
	private static double stopRate(double angle, double wDec, double tau) {
		if (wDec < 1e-6) {
			return 0;
		}
		double c = angle / (tau * wDec);
		double x = Math.sqrt(2 * c) + c / 3;
		for (int i = 0; i < 3; i++) {
			if (x < 1e-9) {
				break;
			}
			x -= (x - Math.log1p(x) - c) * (1 + x) / x;
		}
		return Math.max(0, x) * wDec;
	}

	/** Time for a pursuer at {@code speed} to meet a target at relative position r moving at v. */
	static double interceptTime(double rx, double ry, double vx, double vy, double speed) {
		double a = vx * vx + vy * vy - speed * speed;
		double b = 2 * (rx * vx + ry * vy);
		double c = rx * rx + ry * ry;
		if (Math.abs(a) < 1e-6) {
			return b < -1e-9 ? -c / b : Math.sqrt(c) / speed;
		}
		double disc = b * b - 4 * a * c;
		if (disc < 0) {
			return Math.sqrt(c) / speed;
		}
		double sq = Math.sqrt(disc);
		double t1 = (-b - sq) / (2 * a), t2 = (-b + sq) / (2 * a);
		double t = Math.min(t1, t2);
		if (t < 0) {
			t = Math.max(t1, t2);
		}
		return t < 0 ? Math.sqrt(c) / speed : Math.min(t, 400);
	}

	// ── Echo handling ────────────────────────────────────────────────

	private double echoX, echoY;

	private void locate(SonarContact c, Vec3 pos) {
		double dz = Double.isFinite(c.estimatedDepth()) ? c.estimatedDepth() - pos.z() : 0;
		double ground = Math.sqrt(Math.max(0, c.range() * c.range() - dz * dz));
		echoX = pos.x() + Math.sin(c.bearing()) * ground;
		echoY = pos.y() + Math.cos(c.bearing()) * ground;
	}

	private void absorbReturns(List<SonarContact> returns, Vec3 pos, long tick, double dt) {
		double tAge = Math.min((tick - targetTick) * dt, COAST_SECONDS);
		double ptx = tx + tvx * tAge, pty = ty + tvy * tAge;
		double oAge = (tick - ownerTick) * dt;
		double pox = ox + ovx * oAge, poy = oy + ovy * oAge;
		double sinceTarget = (tick - (lastFixTick < 0 ? missionTick : lastFixTick)) * dt;
		double sinceOwner = (tick - (ownerFixTick < 0 ? missionTick : ownerFixTick)) * dt;

		// Pick, for each hull, the echo that fits it best.
		SonarContact tBest = null, oBest = null;
		double tCost = Double.MAX_VALUE, oCost = Double.MAX_VALUE;
		double tBestX = 0, tBestY = 0, oBestX = 0, oBestY = 0;
		double tAsOwner = Double.MAX_VALUE;
		for (SonarContact c : returns) {
			if (!(c.range() > 0)) {
				continue;
			}
			locate(c, pos);
			double noise = 25 + 0.04 * c.range();
			// A straight-running hull stays near its track; allow for a turn, bounded by top speed.
			double tGate = noise + (lastFixTick < 0 ? briefingError : 0) + 7.0 * sinceTarget;
			double oGate = noise + 7.0 * sinceOwner;
			double dTrack = Math.hypot(echoX - ptx, echoY - pty);
			double dLast = Math.hypot(echoX - lastFixX, echoY - lastFixY);
			double reach = noise + (lastFixTick < 0 ? briefingError : 0) + SUB_TOP_SPEED * sinceTarget;
			double asT = dLast < reach ? dTrack / tGate : Double.MAX_VALUE;
			double dOwner = Math.hypot(echoX - pox, echoY - poy);
			double asO = dOwner < oGate ? dOwner / oGate : Double.MAX_VALUE;
			if (asT < tCost) {
				tCost = asT;
				tBest = c;
				tBestX = echoX;
				tBestY = echoY;
				tAsOwner = asO;
			}
			if (asO < oCost) {
				oCost = asO;
				oBest = c;
				oBestX = echoX;
				oBestY = echoY;
			}
		}
		if (tBest != null && tBest == oBest) {
			// One echo wanted by both tracks. Give it to the launcher unless it is clearly the target.
			if (tCost < 0.5 * oCost) {
				oBest = null;
			} else {
				tBest = null;
			}
		}
		if (oBest != null && oCost < Double.MAX_VALUE) {
			double span = (tick - ownerTick) * dt;
			if (ownerFixTick < 0 || span >= 2.0) {
				if (ownerFixTick >= 0 && span > 0.5) {
					double nvx = (oBestX - ox) / span, nvy = (oBestY - oy) / span;
					ovx += 0.5 * (nvx - ovx);
					ovy += 0.5 * (nvy - ovy);
				}
				ox = oBestX;
				oy = oBestY;
				ownerTick = tick;
			}
			ownerFixTick = tick;
		}
		if (tBest == null || tCost == Double.MAX_VALUE) {
			return;
		}
		// The launcher must not be an equally good explanation of the echo we are about to chase.
		if (tAsOwner < Double.MAX_VALUE && tAsOwner < 2.0 * tCost) {
			return;
		}
		// Nor may the echo lie where the launcher could have gone since it was last placed, unless
		// this very ping shows the launcher somewhere else.
		if (oBest == null || oCost == Double.MAX_VALUE) {
			double couldReach = 25 + 0.04 * tBest.range() + 16.0 * sinceOwner + 40;
			if (Math.hypot(tBestX - pox, tBestY - poy) < couldReach
					|| Math.hypot(tBestX - ox, tBestY - oy) < couldReach) {
				return;
			}
		}
		hx[hHead] = tBestX;
		hy[hHead] = tBestY;
		ht[hHead] = tick;
		hr[hHead] = tBest.range();
		hHead = (hHead + 1) % HISTORY;
		hCount = Math.min(hCount + 1, HISTORY);
		fixes++;
		lastFixTick = tick;
		lastFixX = tBestX;
		lastFixY = tBestY;
		double depth = Double.isFinite(tBest.estimatedDepth()) ? tBest.estimatedDepth() : Double.NaN;
		hz[(hHead - 1 + HISTORY) % HISTORY] = depth;
		if (!Double.isNaN(depth)) {
			double w = fixes == 1 ? 1.0 : Geo.clamp(60.0 / Math.max(tBest.range(), 1), 0.08, 0.7);
			double carried = tz + tvz * Math.min((tick - targetTick) * dt, 5.0);
			tz = carried + w * (depth - carried);
		}
		fitTrack(tick, tBest.range(), dt, tBestX, tBestY);
	}

	/** Depth and depth rate from the same echoes, weighted the same way. */
	private void fitDepth(long tick, double dt, double window) {
		int n = 0;
		double sw = 0, st = 0, sz = 0, stt = 0, stz = 0;
		for (int i = 0; i < hCount; i++) {
			int idx = (hHead - 1 - i + HISTORY) % HISTORY;
			double t = (ht[idx] - tick) * dt;
			if (-t > 12.0) {
				break;
			}
			if (Double.isNaN(hz[idx])) {
				continue;
			}
			double w = 1.0 / Geo.sq(Math.max(0.5, 0.02 * hr[idx]));
			n++;
			sw += w;
			st += w * t;
			sz += w * hz[idx];
			stt += w * t * t;
			stz += w * t * hz[idx];
		}
		double den = sw * stt - st * st;
		if (n >= 4 && den > 1e-9 * sw * sw) {
			double vz = Geo.clamp((sw * stz - st * sz) / den, -6.0, 6.0);
			tvz = n >= 8 ? vz : 0.5 * vz; // from a handful of echoes it is a hint, not a measurement
			tz = (sz - vz * st) / sw;
		} else {
			tvz = 0;
		}
	}

	/** Least-squares straight track through the recent fixes; longer memory at long range. */
	private void fitTrack(long tick, double range, double dt, double fixX, double fixY) {
		double window = Geo.clamp(range / 60.0, 5.0, 30.0);
		int n = 0;
		double sw = 0, st = 0, sx = 0, sy = 0, stt = 0, stx = 0, sty = 0;
		double oldest = 0;
		for (int i = 0; i < hCount; i++) {
			int idx = (hHead - 1 - i + HISTORY) % HISTORY;
			double t = (ht[idx] - tick) * dt;
			if (-t > window) {
				break;
			}
			// An echo is as good as the range it was taken at: close in, the latest ones decide.
			double w = 1.0 / Geo.sq(Math.max(1.0, 0.025 * hr[idx]));
			n++;
			oldest = -t;
			sw += w;
			st += w * t;
			sx += w * hx[idx];
			sy += w * hy[idx];
			stt += w * t * t;
			stx += w * t * hx[idx];
			sty += w * t * hy[idx];
		}
		double den = sw * stt - st * st;
		if (n >= 4 && den > 1e-9 * sw * sw && oldest >= 3.0) {
			double vx = (sw * stx - st * sx) / den, vy = (sw * sty - st * sy) / den;
			double v = Math.hypot(vx, vy);
			if (v > 16.0) {
				vx *= 16.0 / v;
				vy *= 16.0 / v;
			}
			tvx = vx;
			tvy = vy;
			tx = (sx - vx * st) / sw;
			ty = (sy - vy * st) / sw;
			if (v > 2.0) {
				hullHeading = Math.atan2(vx, vy);
			}
			fitDepth(tick, dt, window);
		} else {
			// Too little history for a velocity: keep the briefed one, take the position.
			tx = fixX;
			ty = fixY;
		}
		targetTick = tick;
	}
}
