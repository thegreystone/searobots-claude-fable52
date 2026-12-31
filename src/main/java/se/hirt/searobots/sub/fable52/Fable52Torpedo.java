package se.hirt.searobots.sub.fable52;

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
 * There is one thing the two hulls do differ in: the launcher pings like a metronome, and the
 * briefing says on which beat. A ping is deafening and gives a bearing good to a fraction of a
 * degree, so on every beat the weapon knows for certain which echo is its own boat - and with that,
 * that any echo which could not have come from where the launcher can be is the target.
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
	private int hCount, hHead;
	/** How well the briefed position can be trusted before the first own fix (metres). */
	private double briefingError = 250.0;

	// Launcher track
	private double ox, oy, ovx, ovy;
	private long ownerTick;
	private long ownerFixTick = -1;

	private boolean clear;
	private String phase;

	// ── Telling the launcher apart by its sonar ──
	/** Nothing but an active ping is this loud in a weapon's ears. */
	private static final double LOUD = 36.0;
	/** A tick on which the launcher pinged, and the ticks between its pings (0 = not briefed). */
	private long ownerPingTick = -1;
	private int ownerPingPeriod;
	/** Where the launcher last was for certain, when, and from how far off that was measured. */
	private double sureX, sureY, sureRange;
	private long sureTick;
	private int sureFixes;
	/** An echo that pinged on the launcher's beat without fitting its track: never a target. */
	private double vetoX, vetoY;
	private long vetoTick = -1;
	private final double[] loud = new double[4];
	private final double[] loudSigma = new double[4];
	private int loudCount;
	/** Which way round the land in the way (0 = nothing in the way), and the detour in force. */
	private int landSide;
	private double landOffset;
	/** Range to the target when last worked out. */
	private double lastRange = 1e9;
	/** Heading of the target when it was last seen making way. */
	private double targetHeading;
	/** Hull distance inside which this weapon finishes the target (0 = only by touching). */
	private double killRadius;
	private double areaExtent = 7000.0;

	// Chart of the water a weapon can swim in, filled in as needed, and a route search over it.
	private static final double CELL = 100.0;
	private int gn;
	private double gOrigin;
	private byte[] wet;
	private float[] gCost, gHeapKey;
	private int[] gParent, gStamp, gHeap;
	private int gHeapSize, gSearch;
	private final double[] routeX = new double[40];
	private final double[] routeY = new double[40];
	private int routeLength, routeIndex;
	private long routeTick = -100000;
	private double routeHeading = Double.NaN;

	@Override
	public void onLaunch(TorpedoLaunchContext context) {
		terrain = context.terrain();
		if (context.config() != null && context.config().battleArea() != null) {
			areaExtent = Math.max(1000.0, context.config().battleArea().extent());
		}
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
					ownerPingTick = Long.parseLong(f[13]);
					ownerPingPeriod = Integer.parseInt(f[14]);
				}
				if (f.length >= 16) {
					killRadius = Double.parseDouble(f[15]);
				}
			}
		} catch (NumberFormatException e) {
			haveTarget = false;
		}
		lastFixX = tx;
		lastFixY = ty;
		sureX = ox;
		sureY = oy;
		targetHeading = Math.hypot(tvx, tvy) > 0.5 ? Math.atan2(tvx, tvy) : launchHeading + Math.PI;
	}

	private boolean beatKnown() {
		return ownerPingTick >= 0 && ownerPingPeriod >= 100 && ownerPingPeriod <= 1000;
	}

	/**
	 * Own pings are timed so that one in four leaves on the launcher's beat: echo and ping then
	 * come back from the same instant and can be matched by bearing alone.
	 */
	private boolean pingSlot(long tick) {
		if (!beatKnown() || (lastRange < 320 && fixes > 0)) {
			return true; // close in, every look counts for more than knowing where the launcher is
		}
		long toNext = Math.floorMod(ownerPingTick - tick, (long) ownerPingPeriod);
		double quarter = ownerPingPeriod / 4.0;
		return toNext == 0 || toNext == Math.round(quarter) || toNext == Math.round(2 * quarter)
				|| toNext == Math.round(3 * quarter);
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
			sureTick = missionTick;
		}
		var pose = in.self();
		Vec3 pos = pose.position();
		double speed = Math.max(in.speed(), 1.0);
		double dt = in.deltaTimeSeconds();
		double sinceLaunch = (tick - launchTick) * dt;
		// The motor burns fuel only on ticks it is told to run, and it spools down twice as fast as
		// it spools up: resting it every third tick keeps it at 99 % thrust on two thirds of the fuel.
		out.setThrottle((tick - launchTick) % 3 == 2 ? 0.0 : 1.0);

		// ── Sense ──
		if (in.activeSonarCooldownTicks() == 0 && tick - launchTick > 25 && pingSlot(tick)) {
			out.activeSonarPing();
		}
		// A ping made on the launcher's beat is heard here one tick later.
		boolean onBeat = beatKnown() && tick > ownerPingTick && (tick - ownerPingTick - 1) % ownerPingPeriod == 0;
		loudCount = 0;
		if (onBeat) {
			for (SonarContact c : in.sonarContacts()) {
				if (c.signalExcess() > LOUD && loudCount < loud.length) {
					loud[loudCount] = c.bearing();
					loudSigma[loudCount++] = c.bearingUncertainty();
				}
			}
		}
		if (!in.activeSonarReturns().isEmpty()) {
			if (beatKnown()) {
				absorbSure(in.activeSonarReturns(), pos, tick, dt, onBeat);
			} else {
				absorbReturns(in.activeSonarReturns(), pos, tick, dt);
			}
		}

		double oAge = (tick - ownerTick) * dt;
		double opx = ox + ovx * oAge, opy = oy + ovy * oAge;
		double ownerRange = Math.hypot(opx - pos.x(), opy - pos.y());

		if (!haveTarget) {
			out.setRudder(0);
			out.setSternPlanes(0);
			return;
		}

		// ── Where will the target be when we get there? ──
		double age = (tick - targetTick) * dt;
		double px = tx + tvx * age, py = ty + tvy * age;
		double rx = px - pos.x(), ry = py - pos.y();
		double range = Math.hypot(rx, ry);
		lastRange = range;
		double tGo = interceptTime(rx, ry, tvx, tvy, Math.max(speed, 18.0));
		double ax = px + tvx * tGo, ay = py + tvy * tGo;
		double aimZ = tz;
		if (Math.hypot(tvx, tvy) > 1.5) {
			targetHeading = Math.atan2(tvx, tvy);
		}
		// A target sitting in the shallows is still a target: near it, only the beach counts as land.
		shoal = terrain.elevationAt(px, py) > LAND - 4.0;
		shoalX = px;
		shoalY = py;

		// ── Fuse ──
		// The fuse proper only fires within its set radius of the hull. A pass that is not going to
		// come that close still does harm if the weapon goes off at its nearest point, and one that
		// comes within finishing distance need not come any closer.
		if (range < 150 && fixes > 0 && (tick - lastFixTick) * dt < 2.7 && sinceLaunch > 6.0 && ownerRange > 115) {
			double cp = Math.cos(pose.pitch());
			double fx = Math.sin(pose.heading()) * cp, fy = Math.cos(pose.heading()) * cp, fz = Math.sin(pose.pitch());
			double bx = pos.x() + fx * 2.5 - px, by = pos.y() + fy * 2.5 - py, bz = pos.z() + fz * 2.5 - tz;
			double sh = Math.sin(targetHeading), ch = Math.cos(targetHeading);
			double now = hullDistance(bx * sh + by * ch, bx * ch - by * sh, bz);
			double step = 0.12;
			double nx = bx + (speed * fx - tvx) * step, ny = by + (speed * fy - tvy) * step, nz = bz + speed * fz * step;
			double next = hullDistance(nx * sh + ny * ch, nx * ch - ny * sh, nz);
			double soft = in.fuelRemaining() < 30 ? 38.0 : 22.0;
			// About to touch the bottom with the hull in reach: better now than against the sand.
			double look = speed * 0.2;
			boolean aground = terrain.elevationAt(pos.x() + fx * look, pos.y() + fy * look) > pos.z() + fz * look - 1.2;
			if (now <= killRadius - 1.5 || (next >= now && now <= soft) || (aground && now <= 40.0)) {
				out.detonate();
				return;
			}
		}

		// A spent weapon that cannot coast onto the target is only a hazard: get rid of it.
		if (in.fuelRemaining() <= 0 && speed < 14.0 && range > 120 && ownerRange > 90) {
			out.detonate();
			return;
		}

		double wantHeading = Geo.bearing(pos.x(), pos.y(), ax, ay);

		// ── Keep clear of the launcher: its hull sets off the fuse just as well ──
		double safe = fuse + 55.0;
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

		// ── Land in the way: go round it ──
		if ((tick - launchTick) % 5 == 0) {
			double reach = range;
			if (clear && range > 300 && !waterTo(pos.x(), pos.y(), ax, ay)) {
				if (tick - routeTick > 150) {
					planRoute(pos.x(), pos.y(), ax, ay);
					routeTick = tick;
				}
				if (routeLength > 0) {
					// Steer for the furthest point of the route that can be reached in a straight line.
					while (routeIndex < routeLength - 1
							&& waterTo(pos.x(), pos.y(), routeX[routeIndex + 1], routeY[routeIndex + 1])) {
						routeIndex++;
					}
					while (routeIndex < routeLength - 1
							&& Math.hypot(routeX[routeIndex] - pos.x(), routeY[routeIndex] - pos.y()) < 150) {
						routeIndex++;
					}
					routeHeading = Geo.bearing(pos.x(), pos.y(), routeX[routeIndex], routeY[routeIndex]);
					reach = Math.hypot(routeX[routeIndex] - pos.x(), routeY[routeIndex] - pos.y());
				} else {
					routeHeading = Double.NaN;
				}
			} else {
				routeHeading = Double.NaN;
				routeLength = 0;
			}
			landOffset = detour(pos, Double.isNaN(routeHeading) ? wantHeading : routeHeading, reach);
		}
		if (!Double.isNaN(routeHeading) && clear) {
			wantHeading = routeHeading;
		}
		wantHeading = Geo.norm(wantHeading + landOffset);

		// ── Depth ──
		double floorHere = terrain.elevationAt(pos.x(), pos.y());
		double sinH = Math.sin(pose.heading()), cosH = Math.cos(pose.heading());
		double floorAhead = floorHere;
		for (double d = 30; d <= Math.min(260, range + 30); d += 46) {
			floorAhead = Math.max(floorAhead, terrain.elevationAt(pos.x() + sinH * d, pos.y() + cosH * d));
		}
		// Run in shallow and come down onto the target late: sound carries over the ridges up there,
		// and there is less sea floor to hit. Late, but not steeply: a weapon diving hard at a boat
		// that hugs the bottom cannot pull out again.
		double wantZ = Math.max(aimZ, Math.min(-38.0, aimZ + (range - 260.0) / 3.2));
		double minZ = floorAhead + (range < 150 ? 4 : 14);
		if (shoal && range < SHOAL_REACH) {
			minZ = Math.min(minZ, floorAhead + 3.0);
		}
		wantZ = Math.min(Math.max(wantZ, minZ), Math.max(-4.0, Math.min(minZ, -1.5)));
		double wantPitch = Math.atan2(wantZ - pos.z(), Math.min(Math.max(range, 30.0), 260));
		if (pos.z() < minZ) {
			wantPitch = Math.max(wantPitch, Math.toRadians(25));
		}
		double room = pos.z() - floorAhead;
		wantPitch = Geo.clamp(wantPitch, Math.toRadians(room < 45 ? -9 : (room < 90 ? -20 : -32)), Math.toRadians(40));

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
		if ((tick - launchTick) % 25 == 0 || phase == null) {
			phase = (!clear ? "RUNOUT" : (fixes == 0 ? "BLIND" : (range < 400 ? "TERMINAL" : "HOMING"))) + " o"
					+ sureFixes + " t" + fixes + (landSide != 0 ? " land" : "") + (vetoTick >= 0 ? " veto" : "");
		}
		out.publishDiagnostics(px, py, tz, Geo.norm(Math.atan2(tvx, tvy)), Math.hypot(tvx, tvy), ax, ay, aimZ, phase);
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

	/**
	 * Distance from a point to the hull of a submarine, in the hull's own axes (forward, right, up).
	 * The hull is an ellipsoid 76 m long, 11 m wide and 9 m high.
	 */
	static double hullDistance(double f, double r, double u) {
		final double a = 38.0, b = 5.5, c = 4.5;
		if (Geo.sq(f / a) + Geo.sq(r / b) + Geo.sq(u / c) <= 1.0) {
			return 0;
		}
		// The nearest point of the hull is q = (a²f/(a²+t), b²r/(b²+t), c²u/(c²+t)) for the t >= 0
		// that puts q on the surface.
		double lo = 0, hi = a * Math.sqrt(f * f + r * r + u * u);
		for (int i = 0; i < 36; i++) {
			double t = 0.5 * (lo + hi);
			double v = Geo.sq(a * f / (a * a + t)) + Geo.sq(b * r / (b * b + t)) + Geo.sq(c * u / (c * c + t));
			if (v > 1.0) {
				lo = t;
			} else {
				hi = t;
			}
		}
		double t = 0.5 * (lo + hi);
		double qf = a * a * f / (a * a + t), qr = b * b * r / (b * b + t), qu = c * c * u / (c * c + t);
		return Math.sqrt(Geo.sq(f - qf) + Geo.sq(r - qr) + Geo.sq(u - qu));
	}

	// ── Route round land ─────────────────────────────────────────────

	private boolean wetCell(int c, int r) {
		if (c < 0 || r < 0 || c >= gn || r >= gn) {
			return false;
		}
		int i = r * gn + c;
		if (wet[i] == 0) {
			double cx = gOrigin + c * CELL, cy = gOrigin + r * CELL;
			double top = terrain.elevationAt(cx, cy);
			for (int k = 0; k < 4 && top <= LAND; k++) {
				top = Math.max(top, terrain.elevationAt(cx + ((k & 1) == 0 ? -40 : 40), cy + (k < 2 ? -40 : 40)));
			}
			wet[i] = (byte) (top <= LAND ? 1 : 2);
		}
		return wet[i] == 1;
	}

	/** True if the straight line between the points stays in water a weapon can swim in. */
	private boolean waterTo(double x0, double y0, double x1, double y1) {
		double dx = x1 - x0, dy = y1 - y0;
		double dist = Math.hypot(dx, dy);
		int steps = Math.max(1, (int) (dist / 40.0));
		for (int i = 1; i <= steps; i++) {
			double t = (double) i / steps;
			if (dry(x0 + dx * t, y0 + dy * t)) {
				return false;
			}
		}
		return true;
	}

	/** Shortest way through swimmable water from one point to (the neighbourhood of) another. */
	private void planRoute(double x0, double y0, double x1, double y1) {
		routeLength = 0;
		routeIndex = 0;
		if (wet == null) {
			gn = (int) Math.ceil(2 * areaExtent / CELL) + 5;
			gOrigin = -(gn - 1) * CELL / 2.0;
			int total = gn * gn;
			wet = new byte[total];
			gCost = new float[total];
			gParent = new int[total];
			gStamp = new int[total];
			gHeap = new int[total * 4 + 16];
			gHeapKey = new float[total * 4 + 16];
		}
		int sc = (int) Math.round((x0 - gOrigin) / CELL), sr = (int) Math.round((y0 - gOrigin) / CELL);
		int tc = (int) Math.round((x1 - gOrigin) / CELL), tr = (int) Math.round((y1 - gOrigin) / CELL);
		if (sc < 0 || sr < 0 || sc >= gn || sr >= gn || tc < 0 || tr < 0 || tc >= gn || tr >= gn) {
			return;
		}
		gSearch++;
		gHeapSize = 0;
		int start = sr * gn + sc;
		gStamp[start] = gSearch;
		gCost[start] = 0;
		gParent[start] = -1;
		heapPush(start, 0);
		int goal = -1, expanded = 0;
		while (gHeapSize > 0 && expanded < 9000) {
			float key = gHeapKey[0];
			int cur = heapPop();
			int cc = cur % gn, cr = cur / gn;
			float h = (float) (Math.hypot(cc - tc, cr - tr) * CELL);
			if (key > gCost[cur] + h + 0.5f) {
				continue;
			}
			expanded++;
			if (Math.abs(cc - tc) <= 1 && Math.abs(cr - tr) <= 1) {
				goal = cur;
				break;
			}
			for (int dr = -1; dr <= 1; dr++) {
				for (int dc = -1; dc <= 1; dc++) {
					if ((dr == 0 && dc == 0) || !openCell(cc + dc, cr + dr)) {
						continue;
					}
					if (dr != 0 && dc != 0 && (!openCell(cc + dc, cr) || !openCell(cc, cr + dr))) {
						continue; // no cutting corners past a headland
					}
					int ni = (cr + dr) * gn + cc + dc;
					float g = gCost[cur] + (dr != 0 && dc != 0 ? 141.4f : 100f);
					if (gStamp[ni] == gSearch && g >= gCost[ni]) {
						continue;
					}
					gStamp[ni] = gSearch;
					gCost[ni] = g;
					gParent[ni] = cur;
					heapPush(ni, g + (float) (Math.hypot(cc + dc - tc, cr + dr - tr) * CELL));
				}
			}
		}
		if (goal < 0) {
			return;
		}
		int len = 0;
		for (int i = goal; i != -1; i = gParent[i]) {
			len++;
		}
		// Thin the chain out to what fits, keeping the end.
		int keep = Math.min(len, routeX.length);
		int idx = len - 1, i = goal;
		while (i != -1) {
			int slot = (int) ((long) idx * (keep - 1) / Math.max(1, len - 1));
			routeX[slot] = gOrigin + (i % gn) * CELL;
			routeY[slot] = gOrigin + (i / gn) * CELL;
			idx--;
			i = gParent[i];
		}
		routeLength = keep;
	}

	private void heapPush(int cell, float key) {
		if (gHeapSize >= gHeap.length) {
			return;
		}
		int i = gHeapSize++;
		while (i > 0) {
			int p = (i - 1) >> 1;
			if (gHeapKey[p] <= key) {
				break;
			}
			gHeap[i] = gHeap[p];
			gHeapKey[i] = gHeapKey[p];
			i = p;
		}
		gHeap[i] = cell;
		gHeapKey[i] = key;
	}

	private int heapPop() {
		int top = gHeap[0];
		gHeapSize--;
		if (gHeapSize > 0) {
			int cell = gHeap[gHeapSize];
			float key = gHeapKey[gHeapSize];
			int i = 0;
			while (true) {
				int l = 2 * i + 1;
				if (l >= gHeapSize) {
					break;
				}
				int r = l + 1;
				int m = (r < gHeapSize && gHeapKey[r] < gHeapKey[l]) ? r : l;
				if (gHeapKey[m] >= key) {
					break;
				}
				gHeap[i] = gHeap[m];
				gHeapKey[i] = gHeapKey[m];
				i = m;
			}
			gHeap[i] = cell;
			gHeapKey[i] = key;
		}
		return top;
	}

	// ── Land ─────────────────────────────────────────────────────────

	/** Water a weapon can swim in: it runs shallow, but it does not climb beaches. */
	private static final double LAND = -11.0;
	/** What still counts as water close to a target that sits in the shallows. */
	private static final double BEACH = -3.5;
	private static final double SHOAL_REACH = 450.0;
	private boolean shoal;
	private double shoalX, shoalY;

	private boolean dry(double x, double y) {
		double e = terrain.elevationAt(x, y);
		if (e <= LAND) {
			return false;
		}
		return !(shoal && e <= BEACH && Geo.sq(x - shoalX) + Geo.sq(y - shoalY) < SHOAL_REACH * SHOAL_REACH);
	}

	/** A chart cell the route may use: open water, or shallows around a target that sits in them. */
	private boolean openCell(int c, int r) {
		if (wetCell(c, r)) {
			return true;
		}
		if (!shoal || c < 0 || r < 0 || c >= gn || r >= gn) {
			return false;
		}
		double cx = gOrigin + c * CELL, cy = gOrigin + r * CELL;
		if (Geo.sq(cx - shoalX) + Geo.sq(cy - shoalY) > SHOAL_REACH * SHOAL_REACH) {
			return false;
		}
		for (int k = 0; k < 5; k++) {
			double sx = k == 4 ? cx : cx + ((k & 1) == 0 ? -40 : 40), sy = k == 4 ? cy : cy + (k < 2 ? -40 : 40);
			if (terrain.elevationAt(sx, sy) > BEACH) {
				return false;
			}
		}
		return true;
	}

	private boolean waterAlong(Vec3 pos, double heading, double reach) {
		double s = Math.sin(heading), c = Math.cos(heading);
		for (double d = 40; d <= reach; d += 40) {
			if (dry(pos.x() + s * d, pos.y() + c * d)) {
				return false;
			}
		}
		return true;
	}

	/** Smallest change of heading that keeps the next stretch of the run in water. */
	private double detour(Vec3 pos, double want, double range) {
		double reach = Geo.clamp(range, 160.0, 640.0);
		if (waterAlong(pos, want, reach)) {
			landSide = 0;
			return 0;
		}
		double step = Math.toRadians(13);
		int same = landSide != 0 ? landSide : 1;
		int bestSame = -1, bestOther = -1;
		for (int i = 1; i <= 9 && (bestSame < 0 || bestOther < 0); i++) {
			if (bestSame < 0 && waterAlong(pos, want + same * step * i, reach)) {
				bestSame = i;
			}
			if (bestOther < 0 && waterAlong(pos, want - same * step * i, reach)) {
				bestOther = i;
			}
		}
		if (bestSame < 0 && bestOther < 0) {
			return landSide * step * 9;
		}
		// Stay on the side already chosen unless the other one is much the shorter way round.
		boolean keep;
		if (bestOther < 0) {
			keep = true;
		} else if (bestSame < 0) {
			keep = false;
		} else {
			keep = landSide == 0 ? bestSame <= bestOther : bestSame <= bestOther + 2;
		}
		int side = keep ? same : -same;
		int steps = keep ? bestSame : bestOther;
		landSide = side;
		return side * (step * steps + Math.toRadians(7));
	}

	// ── Echo handling ────────────────────────────────────────────────

	private double echoX, echoY;

	private void locate(SonarContact c, Vec3 pos) {
		double dz = Double.isFinite(c.estimatedDepth()) ? c.estimatedDepth() - pos.z() : 0;
		double ground = Math.sqrt(Math.max(0, c.range() * c.range() - dz * dz));
		echoX = pos.x() + Math.sin(c.bearing()) * ground;
		echoY = pos.y() + Math.cos(c.bearing()) * ground;
	}

	/**
	 * Sorts the echoes of one ping with the launcher's sonar beat to go by.
	 * <p>
	 * A submarine cannot be further from where it was last known to be than its top speed allows.
	 * An echo outside that circle around the launcher's last certain position is therefore the
	 * target, and so is one that, on the beat, does not lie where the launcher's ping came from.
	 * An echo that does ping on the beat is left alone whatever else speaks against it.
	 */
	private void absorbSure(List<SonarContact> returns, Vec3 pos, long tick, double dt, boolean onBeat) {
		double tAge = (tick - targetTick) * dt;
		double ptx = tx + tvx * tAge, pty = ty + tvy * tAge;
		double oAge = (tick - ownerTick) * dt;
		double pox = ox + ovx * oAge, poy = oy + ovy * oAge;
		double sureAge = (tick - sureTick) * dt;
		boolean vetoLive = vetoTick >= 0 && tick - vetoTick <= ownerPingPeriod + 10;

		SonarContact tBest = null, oBest = null;
		double tD = Double.MAX_VALUE, oD = Double.MAX_VALUE;
		double tBestX = 0, tBestY = 0, oBestX = 0, oBestY = 0;
		int sure = 0;
		double sX = 0, sY = 0, sR = 0;
		SonarContact stray = null;
		double strayX = 0, strayY = 0;
		for (SonarContact c : returns) {
			if (!(c.range() > 0)) {
				continue;
			}
			locate(c, pos);
			double sigma = Double.isFinite(c.bearingUncertainty()) ? Math.max(c.bearingUncertainty(), 0) : 0.2;
			double slack = 40 + 0.12 * Math.max(c.range(), sureRange) + 4.0 * sigma * c.range();
			boolean reachable = Math.hypot(echoX - sureX, echoY - sureY) <= SUB_TOP_SPEED * sureAge + slack;
			boolean pinged = false;
			boolean offBeat = onBeat && loudCount > 0;
			for (int i = 0; i < loudCount; i++) {
				double d = Math.abs(Geo.wrap(c.bearing() - loud[i]));
				double s = Math.hypot(sigma, loudSigma[i]);
				pinged |= d <= Math.max(Math.toRadians(2.0), 4.0 * s);
				offBeat &= d > Math.max(Math.toRadians(3.5), 7.0 * s);
			}
			boolean vetoed = vetoLive && Math.hypot(echoX - vetoX, echoY - vetoY) <= SUB_TOP_SPEED
					* (tick - vetoTick) * dt + 40 + 0.12 * c.range() + 4.0 * sigma * c.range();
			if (pinged && reachable) {
				sure++;
				sX = echoX;
				sY = echoY;
				sR = c.range();
			} else if (pinged) {
				stray = c;
				strayX = echoX;
				strayY = echoY;
			}
			if (offBeat || (!reachable && !pinged && !vetoed)) {
				double d = Math.hypot(echoX - ptx, echoY - pty);
				if (d < tD) {
					tD = d;
					tBest = c;
					tBestX = echoX;
					tBestY = echoY;
				}
			} else if (reachable) {
				double d = Math.hypot(echoX - pox, echoY - poy);
				if (d < oD) {
					oD = d;
					oBest = c;
					oBestX = echoX;
					oBestY = echoY;
				}
			}
		}
		if (stray != null) {
			if (sure == 1) {
				// Two boats pinging on the same beat, and the launcher is accounted for: the other
				// one is the target after all.
				vetoTick = -1;
				double d = Math.hypot(strayX - ptx, strayY - pty);
				if (d < tD) {
					tD = d;
					tBest = stray;
					tBestX = strayX;
					tBestY = strayY;
				}
			} else {
				// Is the ping explained by where the launcher can be, unseen? Then the echo that
				// happens to lie on the same bearing, out of the launcher's reach, is the target.
				double toOwner = Math.hypot(sureX - pos.x(), sureY - pos.y());
				double circle = SUB_TOP_SPEED * sureAge + 40 + 0.12 * sureRange;
				double width = toOwner <= circle ? Math.PI : Math.asin(circle / toOwner);
				double off = Math.abs(Geo.wrap(stray.bearing() - Geo.bearing(pos.x(), pos.y(), sureX, sureY)));
				if (off <= width + Math.toRadians(2.5)) {
					double d = Math.hypot(strayX - ptx, strayY - pty);
					if (d < tD) {
						tD = d;
						tBest = stray;
						tBestX = strayX;
						tBestY = strayY;
					}
				} else {
					vetoX = strayX;
					vetoY = strayY;
					vetoTick = tick;
				}
			}
		}
		if (sure == 1) {
			double span = (tick - sureTick) * dt;
			if (sureFixes > 0 && span > 1.0 && span < 16.0) {
				ovx += 0.4 * ((sX - sureX) / span - ovx);
				ovy += 0.4 * ((sY - sureY) / span - ovy);
			}
			ox = sureX = sX;
			oy = sureY = sY;
			sureRange = sR;
			ownerTick = sureTick = ownerFixTick = tick;
			sureFixes++;
		} else if (oBest != null) {
			// Probably the launcher: good enough to steer clear of, not to rule anything out with.
			if ((tick - ownerTick) * dt >= 2.0) {
				ox = oBestX;
				oy = oBestY;
				ownerTick = tick;
			}
			ownerFixTick = tick;
		}
		if (tBest == null) {
			return;
		}
		hx[hHead] = tBestX;
		hy[hHead] = tBestY;
		ht[hHead] = tick;
		hHead = (hHead + 1) % HISTORY;
		hCount = Math.min(hCount + 1, HISTORY);
		fixes++;
		lastFixTick = tick;
		lastFixX = tBestX;
		lastFixY = tBestY;
		if (Double.isFinite(tBest.estimatedDepth())) {
			double w = fixes == 1 || !haveTarget ? 1.0 : Geo.clamp(60.0 / Math.max(tBest.range(), 1), 0.08, 0.7);
			tz += w * (tBest.estimatedDepth() - tz);
		}
		if (!haveTarget) {
			tvx = tvy = 0;
			haveTarget = true;
		}
		fitTrack(tick, tBest.range(), dt, tBestX, tBestY);
	}

	private void absorbReturns(List<SonarContact> returns, Vec3 pos, long tick, double dt) {
		double tAge = (tick - targetTick) * dt;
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
			double asT = (dTrack < tGate && dLast < reach) ? dTrack / tGate : Double.MAX_VALUE;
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
		hx[hHead] = tBestX;
		hy[hHead] = tBestY;
		ht[hHead] = tick;
		hHead = (hHead + 1) % HISTORY;
		hCount = Math.min(hCount + 1, HISTORY);
		fixes++;
		lastFixTick = tick;
		lastFixX = tBestX;
		lastFixY = tBestY;
		if (Double.isFinite(tBest.estimatedDepth())) {
			double w = fixes == 1 ? 1.0 : Geo.clamp(60.0 / Math.max(tBest.range(), 1), 0.08, 0.7);
			tz += w * (tBest.estimatedDepth() - tz);
		}
		fitTrack(tick, tBest.range(), dt, tBestX, tBestY);
	}

	/** Least-squares straight track through the recent fixes; longer memory at long range. */
	private void fitTrack(long tick, double range, double dt, double fixX, double fixY) {
		double window = Geo.clamp(range / 60.0, 5.0, 30.0);
		int n = 0;
		double st = 0, sx = 0, sy = 0, stt = 0, stx = 0, sty = 0;
		double oldest = 0;
		for (int i = 0; i < hCount; i++) {
			int idx = (hHead - 1 - i + HISTORY) % HISTORY;
			double t = (ht[idx] - tick) * dt;
			if (-t > window) {
				break;
			}
			n++;
			oldest = -t;
			st += t;
			sx += hx[idx];
			sy += hy[idx];
			stt += t * t;
			stx += t * hx[idx];
			sty += t * hy[idx];
		}
		double den = n * stt - st * st;
		if (n >= 4 && den > 1e-6 && oldest >= 3.0) {
			double vx = (n * stx - st * sx) / den, vy = (n * sty - st * sy) / den;
			double v = Math.hypot(vx, vy);
			if (v > 16.0) {
				vx *= 16.0 / v;
				vy *= 16.0 / v;
			}
			tvx = vx;
			tvy = vy;
			tx = (sx - vx * st) / n;
			ty = (sy - vy * st) / n;
		} else {
			// Too little history for a velocity: keep the briefed one, take the position.
			tx = fixX;
			ty = fixY;
		}
		targetTick = tick;
	}
}
