package org.appdevforall.codeonthego.targetruntime;

/**
 * Decides whether a Binder caller is CoGo. The app trusts whoever owns CoGo's package name on this device; that reverse trust is accepted and disclosed in the ADFA-7190 plan.
 */
final class CallerCheck {

	/** CoGo's package name. */
	static final String IDE_PACKAGE = "org.appdevforall.codeonthego";

	/**
	 * @param packagesForUid
	 *            what PackageManager.getPackagesForUid returned for the calling uid; may be null
	 * @return true only when the calling uid owns CoGo's package
	 */
	static boolean isIde(String[] packagesForUid) {
		if (packagesForUid == null) {
			return false;
		}
		for (String name : packagesForUid) {
			if (IDE_PACKAGE.equals(name)) {
				return true;
			}
		}
		return false;
	}

	private CallerCheck() {
	}
}
