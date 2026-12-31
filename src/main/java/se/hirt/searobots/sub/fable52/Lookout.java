package se.hirt.searobots.sub.fable52;

/**
 * Search bookkeeping: which parts of the battle area a ping has recently looked into.
 * <p>
 * Sound does not pass through rock. A ping that comes back empty therefore only says the enemy is
 * not anywhere the ping could reach in a straight line; behind an island or a ridge he may still be
 * sitting a kilometre away. The lookout remembers when each chart cell was last covered and
 * proposes the reachable spot from which the most stale water can be looked at.
 */
final class Lookout {

	private static final int RAYS = 120;
	/** One-way loss (dB) the active sonar can afford on top of spreading and still get an echo. */
	private static final double BUDGET_DB = 40.0;
	/** Depth at which the enemy is assumed to be when working out what a ping can see. */
	private static final double TARGET_DEPTH = -70.0;
	/** Depth of the sound line to a boat that rides high over shoal water. */
	private static final double HIGH_LINE = -8.0;
	/** Depth of the sound line to a boat lying deep in a basin: more rock gets in its way. */
	private static final double DEEP_LINE = -105.0;
	private static final double DEEP_WATER = -135.0;

	private final SeaChart chart;
	private final long[] seen;
	double goalX, goalY;
	boolean haveGoal;

	Lookout(SeaChart chart) {
		this.chart = chart;
		this.seen = new long[chart.n * chart.n];
		java.util.Arrays.fill(seen, Long.MIN_VALUE / 4);
	}

	/** Records an empty ping made at (x, y, z). */
	void swept(long tick, double x, double y, double z) {
		int n = chart.n;
		double maxRange = chart.area.extent() * 2.0;
		for (int ray = 0; ray < RAYS; ray++) {
			double h = ray * (Geo.TWO_PI / RAYS);
			double sx = Math.sin(h), sy = Math.cos(h);
			double loss = 0, lossHigh = 0, lossDeep = 0;
			double line = Math.max(z, TARGET_DEPTH) - 15;
			for (double d = 0; d <= maxRange; d += SeaChart.CELL) {
				double px = x + sx * d, py = y + sy * d;
				int c = chart.col(px), r = chart.row(py);
				if (!chart.inGrid(c, r)) {
					break;
				}
				// Sound line from us down (or up) to a boat at the assumed depth in this cell. A boat
				// over a shoal (or aground on a beach) rides high instead: it is judged along a line
				// just under the surface, which only land and reefs interrupt.
				double floor = chart.ownCeilingAt(px, py);
				// Where the water is deep he may be lying deep: only a line that reaches down there
				// counts as having looked.
				boolean deep = chart.deepestAt(px, py) < DEEP_WATER;
				if (floor <= line ? (deep ? lossDeep : loss) <= BUDGET_DB : lossHigh <= BUDGET_DB) {
					seen[r * n + c] = tick;
				}
				if (floor > line) {
					loss += floor >= 0 ? 300 : 150.0 * Math.min((floor - line) / 50.0, 1.0);
				}
				if (floor > HIGH_LINE) {
					lossHigh += floor >= 0 ? 300 : 150.0 * Math.min((floor - HIGH_LINE) / 50.0, 1.0);
				}
				if (floor > DEEP_LINE) {
					lossDeep += floor >= 0 ? 300 : 150.0 * Math.min((floor - DEEP_LINE) / 50.0, 1.0);
				}
				if (loss > BUDGET_DB && lossHigh > BUDGET_DB) {
					break;
				}
			}
		}
	}

	/** Forget everything: the enemy has been seen and lost again, he can be anywhere near there. */
	void forget() {
		java.util.Arrays.fill(seen, Long.MIN_VALUE / 4);
	}

	/** Ticks after which a look into a cell tells nothing any more. */
	private static final double AGE_FULL = 50 * 900.0;
	private static final int WINDOW = 15;
	/** What the goal was worth when it was chosen. */
	private double goalWorth;
	/** How far away by sea the goal was when it was chosen. */
	double goalDistance;

	/** How much a fresh look at the water around a chart cell is worth: old looks count for little. */
	private double worth(long tick, int c, int r) {
		int n = chart.n;
		double sum = 0;
		for (int dr = -WINDOW; dr <= WINDOW; dr += 5) {
			for (int dc = -WINDOW; dc <= WINDOW; dc += 5) {
				int rr = r + dr, cc = c + dc;
				if (rr < 0 || rr >= n || cc < 0 || cc >= n) {
					continue;
				}
				double wx = chart.cellX(cc), wy = chart.cellY(rr);
				if (chart.deepestAt(wx, wy) > -5 || chart.area.distanceToBoundary(wx, wy) < 0) {
					continue; // dry land or outside: nobody there
				}
				double age = (tick - seen[rr * n + cc]) / AGE_FULL;
				sum += age >= 1 ? 1 : age * age;
			}
		}
		return sum;
	}

	/** We are at the goal: what cannot be seen from here is not going to be seen from here. */
	void arrived(long tick) {
		if (!haveGoal) {
			return;
		}
		int n = chart.n;
		int c = chart.col(goalX), r = chart.row(goalY);
		for (int rr = Math.max(0, r - WINDOW - 2); rr <= Math.min(n - 1, r + WINDOW + 2); rr++) {
			for (int cc = Math.max(0, c - WINDOW - 2); cc <= Math.min(n - 1, c + WINDOW + 2); cc++) {
				seen[rr * n + cc] = tick;
			}
		}
		haveGoal = false;
	}

	/** True if pings made on the way have meanwhile looked at most of what the goal was chosen for. */
	boolean goalFaded(long tick) {
		return haveGoal && worth(tick, chart.col(goalX), chart.row(goalY)) < 0.35 * goalWorth;
	}

	/**
	 * Picks the reachable place from which the most unseen water can be looked at for the least
	 * travelling, preferring (if given) ones close to where the enemy was last known to be - but,
	 * if {@code keepOut} is set, no closer to that spot than that.
	 */
	void chooseGoal(long tick, double x, double y, double hintX, double hintY, boolean hint, double keepOut) {
		int n = chart.n;
		double best = -1;
		chart.flood(x, y);
		for (int r = 2; r < n - 2; r += 5) {
			for (int c = 2; c < n - 2; c += 5) {
				double cx = chart.cellX(c), cy = chart.cellY(r);
				if (!chart.passable(cx, cy)) {
					continue;
				}
				double dist = chart.seaDistance(cx, cy);
				if (dist < 500) {
					continue; // out of reach, or right here
				}
				if (hint && keepOut > 0 && Math.hypot(cx - hintX, cy - hintY) < keepOut) {
					continue; // do not go looking for him inside his own firing range
				}
				double value = worth(tick, c, r);
				if (value < 0.5) {
					continue;
				}
				double score = value / (dist + 1500.0);
				if (hint) {
					score *= 1.0 + 2500.0 / (Math.hypot(cx - hintX, cy - hintY) + 1200.0);
				}
				if (score > best) {
					best = score;
					goalX = cx;
					goalY = cy;
					goalWorth = value;
					goalDistance = dist;
				}
			}
		}
		haveGoal = best > 0;
		if (!haveGoal) {
			// Everything looked at recently: start over.
			forget();
		}
	}
}
