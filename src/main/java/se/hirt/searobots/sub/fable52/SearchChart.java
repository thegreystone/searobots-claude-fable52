package se.hirt.searobots.sub.fable52;

/**
 * Search bookkeeping: where the enemy can still be.
 * <p>
 * Sound does not pass through rock. A ping that comes back empty therefore says the enemy is not
 * anywhere the ping could reach in a straight line - and nothing about the water behind an island
 * or a ridge, where he may be sitting a kilometre away. The lookout keeps a chart of the water the
 * enemy may be in: every empty ping wipes what it could see, every few seconds the rest spreads as
 * far as a submarine could have moved, and an echo collapses it to that one place. The boat goes
 * to the spot from which it can look into the most of what is left, per minute it takes to get
 * there.
 */
final class SearchChart {

	private static final int AZIMUTHS = 360;
	private static final double STEP = 50.0;
	private static final int STEPS = 280;
	private final float[] horizon = new float[AZIMUTHS * STEPS];
	private static final int SCOUT_RAYS = 32;
	/** Reach of the look a candidate vantage point is judged by (metres). */
	private static final double SCOUT_RANGE = 5000.0;
	/** A boat is assumed no deeper than this when working out what a ping can see. */
	private static final double DEEPEST = -80.0;
	/** Ticks in which the enemy can cross one chart cell. */
	private static final long GROW_TICKS = 600;
	/** How far (metres) a sound line may dip into a ridge and still get through. */
	private static final double CLIP = 10.0;

	private final SeaChart chart;
	private final int n;
	private final boolean[] water;
	private boolean[] poss, spare;
	private final float[] depthThere;
	/** Tick at which each cell was last looked into. */
	private final long[] seen;
	private long now;
	/** Ticks after which water that was looked into is as good as never seen. */
	private static final double STALE_TICKS = 50.0 * 600.0;
	private long grownTick = Long.MIN_VALUE / 4;
	private int growCount;
	int possible;
	double goalX, goalY;
	boolean haveGoal;
	/** True when the goal is only a place near unseen water, not one that looks into it. */
	boolean blindGoal;

	SearchChart(SeaChart chart) {
		this.chart = chart;
		this.n = chart.n;
		water = new boolean[n * n];
		poss = new boolean[n * n];
		spare = new boolean[n * n];
		depthThere = new float[n * n];
		seen = new long[n * n];
		java.util.Arrays.fill(seen, Long.MIN_VALUE / 4);
		for (int r = 0; r < n; r++) {
			for (int c = 0; c < n; c++) {
				double cx = chart.cellX(c), cy = chart.cellY(r);
				double floor = chart.ownCeilingAt(cx, cy);
				int i = r * n + c;
				water[i] = floor < -6 && chart.area.distanceToBoundary(cx, cy) > 0;
				// Where in the water column a boat in this cell is looked for: well down, but off the bottom.
				depthThere[i] = (float) Math.min(-5.0, Math.max(floor + 20.0, DEEPEST));
			}
		}
		anywhere();
	}

	/** Nothing is known: he can be in any water there is. */
	void anywhere() {
		possible = 0;
		for (int i = 0; i < poss.length; i++) {
			poss[i] = water[i];
			if (water[i]) {
				possible++;
			}
		}
	}

	/** He has just been seen at (x, y): that is where he is, give or take. */
	void near(double x, double y, double radius) {
		possible = 0;
		for (int r = 0; r < n; r++) {
			for (int c = 0; c < n; c++) {
				int i = r * n + c;
				poss[i] = water[i] && Math.hypot(chart.cellX(c) - x, chart.cellY(r) - y) <= radius;
				if (poss[i]) {
					possible++;
				}
			}
		}
		if (possible == 0) {
			int c = chart.col(x), r = chart.row(y);
			if (chart.inGrid(c, r)) {
				poss[r * n + c] = true;
				possible = 1;
			}
		}
	}

	/** Time passes: wherever he may be, he may by now be a little further on. */
	void grow(long tick) {
		if (tick - grownTick < GROW_TICKS) {
			return;
		}
		grownTick = tick;
		growCount++;
		// Alternate between four and eight neighbours so that the front spreads as a rough circle.
		boolean diagonal = (growCount & 1) == 0;
		int count = 0;
		for (int r = 0; r < n; r++) {
			for (int c = 0; c < n; c++) {
				int i = r * n + c;
				boolean p = poss[i];
				if (!p && water[i]) {
					p = (c > 0 && poss[i - 1]) || (c < n - 1 && poss[i + 1]) || (r > 0 && poss[i - n])
							|| (r < n - 1 && poss[i + n]);
					if (!p && diagonal) {
						p = (c > 0 && r > 0 && poss[i - n - 1]) || (c < n - 1 && r > 0 && poss[i - n + 1])
								|| (c > 0 && r < n - 1 && poss[i + n - 1]) || (c < n - 1 && r < n - 1 && poss[i + n + 1]);
					}
				}
				spare[i] = p;
				if (p) {
					count++;
				}
			}
		}
		boolean[] t = poss;
		poss = spare;
		spare = t;
		possible = count;
	}

	/** Records an empty ping made at (x, y, z): he is in none of the water it looked into. */
	void swept(long tick, double x, double y, double z) {
		now = tick;
		// How steeply the sea floor stands against the sky in every direction, out to every range...
		double reach = 2.0 * chart.area.extent();
		for (int a = 0; a < AZIMUTHS; a++) {
			double h = a * (Geo.TWO_PI / AZIMUTHS);
			double sx = Math.sin(h), sy = Math.cos(h);
			float top = -1e9f;
			int base = a * STEPS;
			boolean land = false;
			for (int k = 0; k < STEPS; k++) {
				double d = (k + 1) * STEP;
				if (!land && d <= reach) {
					double floor = chart.terrain.elevationAt(x + sx * d, y + sy * d);
					if (floor >= 0 && d > 150) {
						land = true;
					} else {
						float slope = (float) ((floor - z) / d);
						if (slope > top) {
							top = slope;
						}
					}
				}
				horizon[base + k] = land ? 1e9f : top;
			}
		}
		// ...and so which cells a boat could not have been in without showing over it.
		for (int r = 0; r < n; r++) {
			double dy = chart.cellY(r) - y;
			for (int c = 0; c < n; c++) {
				int i = r * n + c;
				if (!water[i]) {
					continue;
				}
				double dx = chart.cellX(c) - x;
				double d = Math.sqrt(dx * dx + dy * dy);
				int k = (int) (d / STEP) - 2; // the floor short of the cell, not the cell's own
				boolean inView;
				if (k < 0) {
					inView = true;
				} else {
					double az = Math.atan2(dx, dy);
					if (az < 0) {
						az += Geo.TWO_PI;
					}
					int a = (int) Math.round(az * (AZIMUTHS / Geo.TWO_PI)) % AZIMUTHS;
					inView = (depthThere[i] + CLIP - z) / d >= horizon[a * STEPS + Math.min(k, STEPS - 1)];
				}
				if (inView) {
					seen[i] = tick;
					if (poss[i]) {
						poss[i] = false;
						possible--;
					}
				}
			}
		}
		if (possible <= 0) {
			anywhere(); // looked everywhere and found nothing: the picture was wrong, start over
		}
	}

	/**
	 * Follows one line of sight outward. A boat in a cell is in view if the straight line to it
	 * clears every piece of sea floor on the way. Either wipes the cells in view or adds up how
	 * much still-possible water lies in them.
	 */
	private double look(double x, double y, double z, double sx, double sy, double maxRange, double step, boolean wipe) {
		double horizon = -1e9; // steepest line (rise over run) to any sea floor so far
		double gain = 0;
		int last = -1;
		for (double d = step; d <= maxRange; d += step) {
			double px = x + sx * d, py = y + sy * d;
			int c = chart.col(px), r = chart.row(py);
			if (!chart.inGrid(c, r)) {
				break;
			}
			int i = r * n + c;
			double floor = chart.terrain.elevationAt(px, py);
			if (floor >= 0 && d > 150) {
				break; // land
			}
			if (i != last) {
				last = i;
				if (poss[i] && (depthThere[i] + CLIP - z) / d >= horizon) {
					if (wipe) {
						poss[i] = false;
						possible--;
					} else {
						// Water looked into a moment ago is worth little; water never seen is worth the trip.
						gain += d * Math.min(1.0, (now - seen[i]) / STALE_TICKS);
					}
				}
			}
			double slope = (floor - z) / d;
			if (slope > horizon) {
				horizon = slope;
			}
		}
		return gain;
	}

	/**
	 * Picks the reachable place from which the most water he may be in can be looked into, per
	 * distance to go - but, if {@code keepOut} is set, no closer to (avoidX, avoidY) than that.
	 */
	void chooseGoal(long tick, double x, double y, double z, double avoidX, double avoidY, double keepOut) {
		now = tick;
		if (blindGoal && haveGoal && Math.hypot(goalX - x, goalY - y) < 450) {
			// Came to look at water that cannot be looked into from anywhere, and he was not met: call it searched.
			clearAround(goalX, goalY, 1300);
		}
		if (possible <= 0) {
			anywhere();
		}
		int home = chart.regionAt(x, y);
		double best = 0;
		haveGoal = false;
		blindGoal = false;
		for (int r = 3; r < n - 3; r += 5) {
			for (int c = 3; c < n - 3; c += 5) {
				double cx = chart.cellX(c), cy = chart.cellY(r);
				if (!chart.passable(cx, cy) || (home != 0 && chart.regionAt(cx, cy) != home)) {
					continue;
				}
				double dist = Math.hypot(cx - x, cy - y);
				if (dist < 400) {
					continue;
				}
				if (keepOut > 0 && Math.hypot(cx - avoidX, cy - avoidY) < keepOut) {
					continue; // do not go looking for him inside his own firing range
				}
				double gain = 0;
				for (int ray = 0; ray < SCOUT_RAYS; ray++) {
					double h = ray * (Geo.TWO_PI / SCOUT_RAYS);
					gain += look(cx, cy, z, Math.sin(h), Math.cos(h), SCOUT_RANGE, 100.0, false);
				}
				double score = gain / (dist + 1500.0);
				if (score > best) {
					best = score;
					goalX = cx;
					goalY = cy;
					haveGoal = true;
				}
			}
		}
		if (haveGoal) {
			return;
		}
		// Nothing left that can be looked into from where the boat can go: go and stand next to it.
		double nearest = Double.MAX_VALUE;
		for (int r = 0; r < n; r += 5) {
			for (int c = 0; c < n; c += 5) {
				if (!poss[r * n + c]) {
					continue;
				}
				double px = chart.cellX(c), py = chart.cellY(r);
				int cell = chart.nearestPassable(px, py, home);
				if (cell < 0) {
					continue;
				}
				double cx = chart.cellX(cell % n), cy = chart.cellY(cell / n);
				if (keepOut > 0 && Math.hypot(cx - avoidX, cy - avoidY) < keepOut) {
					continue;
				}
				double d = Math.hypot(cx - x, cy - y) + 2.0 * Math.hypot(cx - px, cy - py);
				if (d < nearest) {
					nearest = d;
					goalX = cx;
					goalY = cy;
					haveGoal = true;
					blindGoal = true;
				}
			}
		}
		if (!haveGoal) {
			anywhere();
		}
	}

	private void clearAround(double x, double y, double radius) {
		for (int r = 0; r < n; r++) {
			for (int c = 0; c < n; c++) {
				int i = r * n + c;
				if (poss[i] && Math.hypot(chart.cellX(c) - x, chart.cellY(r) - y) <= radius) {
					poss[i] = false;
					possible--;
				}
			}
		}
	}
}
