package se.hirt.searobots.sub.fable52;

/**
 * Plot of torpedoes in the water, built from the boat's own active sonar returns. Each ping places
 * every weapon; following them from ping to ping tells which are closing.
 * <p>
 * Whose weapon it is matters less than where it is going: the boat's own torpedoes cannot tell
 * friend from foe either. Anything that closes fast and has the legs to arrive is a threat.
 */
final class WeaponPlot {

	static final int MAX = 24;

	static final class Weapon {
		boolean live;
		/** First seen leaving our own tubes. */
		boolean own;
		/** First seen next to the enemy submarine. */
		boolean hostile;
		double x, y, z, vx, vy;
		long tick, firstTick;
		/** Best guess of the tick it left its tube. */
		long launchTick;
		double range;
		/** Rate at which it is closing on us (m/s, positive = approaching); NaN until seen twice. */
		double closing = Double.NaN;
		int sightings;
		int misses;
		/** How long this kind of weapon runs under power. */
		double endurance;
		/** The last few places it was seen at: one fix to the next is too rough to tell speed by. */
		final double[] pastX = new double[4];
		final double[] pastY = new double[4];
		final long[] pastTick = new long[4];
		int past;

		void remember(long now, double fx, double fy) {
			pastX[past & 3] = fx;
			pastY[past & 3] = fy;
			pastTick[past & 3] = now;
			past++;
		}

		/** Speed made good over the last ten seconds or more; NaN if not seen for that long yet. */
		double madeGood() {
			if (past < 3) {
				return Double.NaN;
			}
			int newest = (past - 1) & 3, oldest = past >= 4 ? past & 3 : 0;
			double span = (pastTick[newest] - pastTick[oldest]) * 0.02;
			if (span < 9.0 || span > 40.0) {
				return Double.NaN;
			}
			return Math.hypot(pastX[newest] - pastX[oldest], pastY[newest] - pastY[oldest]) / span;
		}

		double fuelLeft(long now) {
			double nominal = endurance - (now - launchTick) * 0.02;
			// What it does counts for more than what the book says: a weapon seen making way at
			// speed is under power, however long it has been out.
			if (sightings >= 2 && (now - tick) * 0.02 < 12) {
				double v = madeGood();
				if (Double.isNaN(v)) {
					v = Math.hypot(vx, vy);
				}
				if (v > 17.0) {
					return Math.max(nominal, 30.0);
				}
				if (v > 13.0) {
					return Math.max(nominal, 12.0);
				}
			}
			return nominal;
		}

		double px(long now) {
			return x + vx * (now - tick) * 0.02;
		}

		double py(long now) {
			return y + vy * (now - tick) * 0.02;
		}
	}

	final Weapon[] weapons = new Weapon[MAX];
	/** How long the enemy's weapons run under power: the book figure until one is seen to do better. */
	double hostileEndurance = Engagement.TORPEDO_FUEL;
	private int pendingOwn;
	private long ownLaunchTick = -1;
	private double ownLaunchX, ownLaunchY;

	WeaponPlot() {
		for (int i = 0; i < MAX; i++) {
			weapons[i] = new Weapon();
		}
	}

	void reset() {
		for (Weapon w : weapons) {
			w.live = false;
		}
		pendingOwn = 0;
		ownLaunchTick = -1;
		hostileEndurance = Engagement.TORPEDO_FUEL;
	}

	void noteOwnLaunch(long tick, double x, double y) {
		pendingOwn++;
		ownLaunchTick = tick;
		ownLaunchX = x;
		ownLaunchY = y;
	}

	/** Call once before feeding the returns of a ping. */
	void beginPing() {
		for (Weapon w : weapons) {
			if (w.live) {
				w.misses++;
			}
		}
	}

	/** Feeds one torpedo echo from the current ping. */
	void observe(long tick, double selfX, double selfY, double x, double y, double z, double enemyX, double enemyY,
			boolean enemyKnown) {
		Weapon best = null;
		double bestD = Double.MAX_VALUE;
		for (Weapon w : weapons) {
			if (!w.live) {
				continue;
			}
			double dt = (tick - w.tick) * 0.02;
			double gate = 50 + 28 * Math.min(dt, 25);
			double d = Math.hypot(x - (w.x + w.vx * dt), y - (w.y + w.vy * dt));
			double plain = Math.hypot(x - w.x, y - w.y);
			if (Math.min(d, plain) < gate && d < bestD) {
				bestD = d;
				best = w;
			}
		}
		double range = Math.hypot(x - selfX, y - selfY);
		if (best != null) {
			double dt = (tick - best.tick) * 0.02;
			if (dt > 0.5) {
				best.vx = (x - best.x) / dt;
				best.vy = (y - best.y) / dt;
				best.closing = (best.range - range) / dt;
			}
			best.x = x;
			best.y = y;
			best.z = z;
			best.range = range;
			best.tick = tick;
			best.sightings++;
			best.misses = 0;
			best.remember(tick, x, y);
			double age = (tick - best.launchTick) * 0.02;
			if (!best.own && age > hostileEndurance + 14 && best.madeGood() > 16.5) {
				// Still driving long after the book says it should have stopped: his weapons have
				// longer legs than that, all of them.
				hostileEndurance = Math.min(420.0, age + 45.0);
				for (Weapon w : weapons) {
					if (w.live && !w.own) {
						w.endurance = Math.max(w.endurance, hostileEndurance);
					}
				}
			}
			return;
		}
		Weapon slot = null;
		for (Weapon w : weapons) {
			if (!w.live) {
				slot = w;
				break;
			}
		}
		if (slot == null) {
			return;
		}
		slot.live = true;
		slot.x = x;
		slot.y = y;
		slot.z = z;
		slot.vx = slot.vy = 0;
		slot.tick = slot.firstTick = tick;
		slot.range = range;
		slot.closing = Double.NaN;
		slot.sightings = 1;
		slot.misses = 0;
		slot.past = 0;
		slot.remember(tick, x, y);
		double sinceLaunch = ownLaunchTick < 0 ? 1e9 : (tick - ownLaunchTick) * 0.02;
		slot.own = pendingOwn > 0 && sinceLaunch < 16
				&& Math.hypot(x - ownLaunchX, y - ownLaunchY) < 26 * sinceLaunch + 130;
		slot.hostile = false;
		slot.launchTick = tick;
		slot.endurance = slot.own ? Engagement.OWN_FUEL : hostileEndurance;
		if (slot.own) {
			pendingOwn--;
			slot.launchTick = ownLaunchTick;
		} else if (enemyKnown && Math.hypot(x - enemyX, y - enemyY) < 420) {
			slot.hostile = true;
		}
	}

	/** Drops weapons that are spent or have not echoed for a while. */
	void expire(long tick) {
		for (Weapon w : weapons) {
			if (!w.live) {
				continue;
			}
			double unseen = (tick - w.tick) * 0.02;
			if ((w.misses >= 4 && unseen > 20) || unseen > 60 || w.fuelLeft(tick) < -12) {
				w.live = false;
			}
		}
		if (pendingOwn > 0 && ownLaunchTick >= 0 && (tick - ownLaunchTick) * 0.02 > 20) {
			pendingOwn = 0;
		}
	}

	/** True if the weapon is coming our way and has the legs to arrive. */
	boolean isThreat(Weapon w, long tick, double selfX, double selfY) {
		if (!w.live) {
			return false;
		}
		double fuel = w.fuelLeft(tick);
		if (fuel <= -3) {
			return false;
		}
		double range = Math.hypot(w.px(tick) - selfX, w.py(tick) - selfY);
		boolean coming;
		if (Double.isNaN(w.closing)) {
			coming = w.hostile; // just launched at us; assume the worst until the next ping
		} else if (w.own) {
			// Our own weapon: only if it has plainly turned back on us.
			coming = w.closing > 10 && range < 900 && (tick - w.firstTick) > 50 * 20;
		} else {
			coming = w.closing > 4 || (w.hostile && w.sightings < 3 && w.closing > -4);
			if (coming && !w.hostile && w.closing > 10 && range < 3000) {
				w.hostile = true; // not seen leaving his tubes, but it is plainly his
			}
		}
		return coming && range <= 23.0 * Math.max(fuel, 0) + 300;
	}
}
