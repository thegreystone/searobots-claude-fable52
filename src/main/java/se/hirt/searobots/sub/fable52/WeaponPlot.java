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
	/** How long a weapon that was after us is kept on the plot without an echo. */
	static final double GHOST_SECONDS = 45;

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
		final double[] pastX = new double[8];
		final double[] pastY = new double[8];
		final long[] pastTick = new long[8];
		int past;
		/** Taken to be after us, until it is plainly seen to be going somewhere else. */
		boolean threat;
		/** No longer echoing, but after us when last seen: stepped along as if it still were. */
		boolean ghost;
		double ghostX, ghostY;
		/** Seen leaving his tubes, so its age is known. */
		boolean sawLaunch;
		/** Seen running at full speed at some point. */
		boolean seenFast;
		/** Seconds the last answer of {@link #approach} was measured over. */
		double approachSpan;

		void remember(long now, double fx, double fy) {
			pastX[past & 7] = fx;
			pastY[past & 7] = fy;
			pastTick[past & 7] = now;
			past++;
		}

		/** Speed made good over the last ten seconds or more; NaN if not seen for that long yet. */
		double madeGood() {
			if (past < 3) {
				return Double.NaN;
			}
			int newest = (past - 1) & 7, oldest = past >= 4 ? (past - 4) & 7 : 0;
			double span = (pastTick[newest] - pastTick[oldest]) * 0.02;
			if (span < 9.0 || span > 40.0) {
				return Double.NaN;
			}
			return Math.hypot(pastX[newest] - pastX[oldest], pastY[newest] - pastY[oldest]) / span;
		}

		/**
		 * Speed at which it has been making for the point, over the longest look the plot has of it
		 * (up to about 25 s); NaN if it has only been seen once. Sonar ranges are good to a few
		 * percent, which from one ping to the next is worth more than the difference between a
		 * weapon in a stern chase and one going the other way: only a longer look tells them apart.
		 */
		double approach(double sx, double sy) {
			approachSpan = 0;
			if (past < 2) {
				return Double.NaN;
			}
			int newest = (past - 1) & 7;
			int pick = -1;
			for (int back = 1; back < Math.min(past, 8); back++) {
				int i = (past - 1 - back) & 7;
				if ((pastTick[newest] - pastTick[i]) * 0.02 > 26.0) {
					break;
				}
				pick = i;
			}
			if (pick < 0) {
				return Double.NaN;
			}
			double span = (pastTick[newest] - pastTick[pick]) * 0.02;
			if (span < 2.0) {
				return Double.NaN;
			}
			approachSpan = span;
			return (Math.hypot(pastX[pick] - sx, pastY[pick] - sy) - Math.hypot(pastX[newest] - sx, pastY[newest] - sy))
					/ span;
		}

		double fuelLeft(long now) {
			return fuelLeft(now, endurance);
		}

		/** Fuel left if this kind of weapon runs for no longer than {@code legs} seconds. */
		double fuelLeft(long now, double legs) {
			double nominal = Math.min(endurance, legs) - (now - launchTick) * 0.02;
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
			return ghost ? ghostX : x + vx * (now - tick) * 0.02;
		}

		double py(long now) {
			return ghost ? ghostY : y + vy * (now - tick) * 0.02;
		}
	}

	final Weapon[] weapons = new Weapon[MAX];
	/**
	 * How long the enemy's weapons are expected to run under power: the book figure until one is seen
	 * to do better. This is what the boat goes by when it weighs up where to be.
	 */
	double hostileEndurance = Engagement.TORPEDO_FUEL;
	/** One of his weapons has been seen to give up when the book says it should. */
	boolean bookLegsSeen;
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
		bookLegsSeen = false;
	}

	/**
	 * How long a weapon of his that is actually in the water is credited with. A motor rested at the
	 * right moments runs half as long again as the book says (ours do), and being wrong about that
	 * with a weapon astern costs the boat: so the long figure, until one of his is seen to stop short.
	 */
	double legs() {
		return bookLegsSeen ? hostileEndurance : Math.max(hostileEndurance, Engagement.OWN_FUEL);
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
			boolean enemyKnown, double echoSpeed) {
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
			if (w.ghost) {
				d = Math.min(d, Math.hypot(x - w.ghostX, y - w.ghostY));
			}
			if (Math.min(d, plain) < gate && d < bestD) {
				bestD = d;
				best = w;
			}
		}
		double range = Math.hypot(x - selfX, y - selfY);
		if (best != null) {
			double dt = (tick - best.tick) * 0.02;
			if (dt > 0.5) {
				best.closing = (best.range - range) / dt;
			}
			best.x = x;
			best.y = y;
			best.z = z;
			best.range = range;
			best.tick = tick;
			best.sightings++;
			best.misses = 0;
			best.ghost = false;
			best.remember(tick, x, y);
			// Course and speed from the longest look up to a quarter of a minute: one ping to the
			// next is too rough to send the boat anywhere by.
			int newest = (best.past - 1) & 7;
			for (int back = Math.min(best.past, 8) - 1; back >= 1; back--) {
				int i = (best.past - 1 - back) & 7;
				double span = (best.pastTick[newest] - best.pastTick[i]) * 0.02;
				if (span <= 16.0 && span > 0.5) {
					best.vx = (x - best.pastX[i]) / span;
					best.vy = (y - best.pastY[i]) / span;
					break;
				}
			}
			double age = (tick - best.launchTick) * 0.02;
			double made = best.madeGood();
			if (!best.own && !Double.isNaN(made)) {
				if (made > 19.0) {
					best.seenFast = true;
				} else if (made < 12.5 && echoSpeed < 16.0 && best.seenFast && best.sawLaunch
						&& age > Engagement.TORPEDO_FUEL - 25 && age < Engagement.TORPEDO_FUEL + 45
						&& hostileEndurance < Engagement.TORPEDO_FUEL + 1) {
					// It was driving and now it is not, just when the book says: that is how long his
					// weapons run.
					bookLegsSeen = true;
					for (Weapon w : weapons) {
						if (w.live && !w.own) {
							w.endurance = Math.min(w.endurance, hostileEndurance + 8);
						}
					}
				}
			}
			if (!best.own && age > hostileEndurance + 14 && made > 16.5) {
				// Still driving long after the book says it should have stopped: his weapons have
				// longer legs than that, all of them.
				hostileEndurance = Math.min(420.0, age + 45.0);
				bookLegsSeen = false;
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
		slot.threat = false;
		slot.ghost = false;
		slot.sawLaunch = false;
		slot.seenFast = false;
		slot.launchTick = tick;
		slot.endurance = slot.own ? Engagement.OWN_FUEL : legs();
		if (slot.own) {
			pendingOwn--;
			slot.launchTick = ownLaunchTick;
		} else if (enemyKnown && Math.hypot(x - enemyX, y - enemyY) < 420) {
			slot.hostile = true;
			slot.sawLaunch = true;
		}
	}

	/**
	 * Steps along the weapons that were after us and have stopped echoing (astern of a boat at speed
	 * the sonar is half deaf, and there is always a ridge somewhere): they are taken to be coming
	 * still, straight for us, until they would have arrived or run dry.
	 */
	void deadReckon(long now, double selfX, double selfY) {
		for (Weapon w : weapons) {
			if (!w.live || w.own || !w.threat) {
				continue;
			}
			double unseen = (now - w.tick) * 0.02;
			if (unseen < 6.5) {
				w.ghost = false;
				continue;
			}
			if (!w.ghost) {
				w.ghost = true;
				w.ghostX = w.x + w.vx * unseen;
				w.ghostY = w.y + w.vy * unseen;
			}
			double dx = selfX - w.ghostX, dy = selfY - w.ghostY;
			double d = Math.hypot(dx, dy);
			if (d < 80) {
				w.live = false; // it would have been here by now
				continue;
			}
			w.ghostX += dx / d * 22.0 * 0.02;
			w.ghostY += dy / d * 22.0 * 0.02;
		}
	}

	/** Drops weapons that are spent or have not echoed for a while. */
	void expire(long tick) {
		for (Weapon w : weapons) {
			if (!w.live) {
				continue;
			}
			double unseen = (tick - w.tick) * 0.02;
			double patience = w.threat && !w.own ? GHOST_SECONDS : 20;
			if ((w.misses >= 4 && unseen > patience) || unseen > 60 || w.fuelLeft(tick) < -12) {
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
		if (w.own) {
			// Our own weapon: only if it has plainly turned back on us.
			coming = !Double.isNaN(w.closing) && w.closing > 10 && range < 900 && (tick - w.firstTick) > 50 * 20;
		} else {
			// A weapon after us makes for us at better than twenty metres a second whether we run or
			// not; how fast the range closes says little, in a stern chase it hardly closes at all.
			double a = w.approach(selfX, selfY);
			if (Double.isNaN(a)) {
				coming = w.hostile || w.threat; // just launched at us; assume the worst until the next ping
			} else if (w.threat) {
				// Once after us it stays so until a good long look says otherwise.
				coming = !(w.approachSpan >= 9.0 && a < 3.0);
			} else {
				coming = a > (w.approachSpan >= 9.0 ? 8.0 : 11.0) || (w.hostile && w.sightings < 3 && a > -6);
			}
			if (coming && !w.hostile && a > 11 && range < 3000) {
				w.hostile = true; // not seen leaving his tubes, but it is plainly his
			}
			w.threat = coming;
		}
		return coming && range <= 23.0 * Math.max(fuel, 0) + 300;
	}
}
