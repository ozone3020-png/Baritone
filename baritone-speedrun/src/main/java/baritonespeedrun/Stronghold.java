package baritonespeedrun;

import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.List;

/**
 * Eye-of-ender triangulation, the way runners locate the stronghold: each throw gives a ray (throw point +
 * flight direction). One ray plus the ring-1 distance prior gives a first guess; two or more rays give a
 * least-squares intersection. Pure math so it can be checked offline and replayed from logged throws.
 */
final class Stronghold {
	record Ray(double x, double z, double dx, double dz) {
		double angleDeg() {
			return Math.toDegrees(Math.atan2(-dx, dz));
		}
	}

	final List<Ray> rays = new ArrayList<>();

	void add(Vec3 from, Vec3 to) {
		add(from.x, from.z, to.x, to.z);
	}

	void add(double fx, double fz, double tx, double tz) {
		double dx = tx - fx, dz = tz - fz;
		double len = Math.hypot(dx, dz);
		if (len < 1e-3) return;
		rays.add(new Ray(fx, fz, dx / len, dz / len));
	}

	/** Best estimate {x, z}, or null with no throws. */
	double[] estimate(int ringDistance) {
		if (rays.isEmpty()) return null;
		Ray last = rays.get(rays.size() - 1);
		double[] fit = leastSquares();
		if (fit != null) return fit;
		return ringGuess(last, ringDistance);
	}

	/**
	 * Point minimising the summed squared distance to every ray's line (all throws count, so a later,
	 * near-parallel throw can't drag the estimate off). Null if the rays are too parallel or it lies behind a throw.
	 */
	double[] leastSquares() {
		if (rays.size() < 2) return null;
		double a11 = 0, a12 = 0, a22 = 0, b1 = 0, b2 = 0;
		for (Ray r : rays) {
			double m11 = 1 - r.dx * r.dx, m12 = -r.dx * r.dz, m22 = 1 - r.dz * r.dz;
			a11 += m11;
			a12 += m12;
			a22 += m22;
			b1 += m11 * r.x + m12 * r.z;
			b2 += m12 * r.x + m22 * r.z;
		}
		double det = a11 * a22 - a12 * a12;
		if (Math.abs(det) < 1e-3 * rays.size()) return null;
		double x = (a22 * b1 - a12 * b2) / det, z = (a11 * b2 - a12 * b1) / det;
		for (Ray r : rays) if ((x - r.x) * r.dx + (z - r.z) * r.dz < -50) return null;
		return new double[]{x, z};
	}

	/** Where the ray crosses the ring-1 circle (radius {@code ring} around 0,0), else 1000 blocks along it. */
	static double[] ringGuess(Ray r, int ring) {
		// |p + t d|^2 = ring^2  ->  t^2 + 2 (p.d) t + |p|^2 - ring^2 = 0
		double pd = r.x * r.dx + r.z * r.dz;
		double c = r.x * r.x + r.z * r.z - (double) ring * ring;
		double disc = pd * pd - c;
		double t = 1000;
		if (disc >= 0) {
			double s = Math.sqrt(disc);
			double t1 = -pd - s, t2 = -pd + s;
			t = t1 > 50 ? t1 : t2 > 50 ? t2 : 1000;
		}
		t = Math.min(t, 3000);
		return new double[]{r.x + r.dx * t, r.z + r.dz * t};
	}

	/** Where to walk for the 2nd throw: a short (~100 block) baseline perpendicular to the ray, so the rays cross at once. */
	static double[] nextThrowPoint(Ray r, double distToEstimate) {
		double along = 30;
		double side = 100;
		return new double[]{r.x + r.dx * along - r.dz * side, r.z + r.dz * along + r.dx * side};
	}
}
