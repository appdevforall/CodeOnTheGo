package org.appdevforall.codeonthego.actions.build

import com.google.common.truth.Truth.assertThat
import org.appdevforall.codeonthego.resources.R
import org.appdevforall.cotg.quickbuild.domain.session.QuickBuildTone
import org.junit.Test

/**
 * Behaviour 1 of Bryan's button spec: while a quick build runs, the button IS the standard
 * build's stop button. The mapping is the whole of that behaviour that can be checked off a
 * device - the repaint itself is device-only - so it is pinned here.
 */
class QuickBuildActionPresentationTest {
	@Test
	fun `a running build shows the Run button's stop icon, not a bolt variant`() {
		// The same static ring and square AbstractCancellableRunAction swaps in, so the two buttons
		// present a running build identically; any bolt variant fails the spec.
		assertThat(QuickBuildAction.iconResFor(QuickBuildTone.BUILDING))
			.isEqualTo(R.drawable.ic_stop_daemons)
	}

	@Test
	fun `an idle button shows the bolt and a failure shows the error bolt`() {
		assertThat(QuickBuildAction.iconResFor(QuickBuildTone.READY))
			.isEqualTo(R.drawable.ic_quick_build)
		assertThat(QuickBuildAction.iconResFor(QuickBuildTone.ERROR))
			.isEqualTo(R.drawable.ic_quick_build_error)
	}

	/**
	 * The regression this split exists to prevent: a full rebuild during ordinary editing and a
	 * daemon respawn are not failures, and painting them with the error tint said "something
	 * broke" when nothing had.
	 */
	@Test
	fun `only a failure is tinted as an error`() {
		assertThat(QuickBuildAction.colorAttrFor(QuickBuildTone.ERROR))
			.isEqualTo(R.attr.colorError)

		listOf(
			QuickBuildTone.READY,
			QuickBuildTone.BUILDING,
			QuickBuildTone.SLOW,
			QuickBuildTone.RECONNECTING,
		).forEach { tone ->
			assertThat(QuickBuildAction.colorAttrFor(tone)).isNotEqualTo(R.attr.colorError)
		}
	}

	@Test
	fun `a slow build keeps a bolt - it is still Quick Build, just not the fast path`() {
		assertThat(QuickBuildAction.iconResFor(QuickBuildTone.SLOW))
			.isEqualTo(R.drawable.ic_quick_build_outline)
	}

	@Test
	fun `each tone gets its own icon - status is never carried by color alone`() {
		// The plan A2 colorblind constraint: the three tones must be distinguishable with the
		// color filter ignored entirely.
		val icons = QuickBuildTone.entries.map { QuickBuildAction.iconResFor(it) }

		assertThat(icons).containsNoDuplicates()
	}

	@Test
	fun `the label moves with the icon so the button never offers two different actions`() {
		// The label is what the overflow menu and the long-press dropdown read. A stop icon
		// labelled "Quick Build" would name the wrong operation.
		assertThat(QuickBuildAction.labelResFor(QuickBuildTone.BUILDING))
			.isEqualTo(R.string.title_cancel_build)
		assertThat(QuickBuildAction.labelResFor(QuickBuildTone.READY))
			.isEqualTo(R.string.quick_build_action_label)
		assertThat(QuickBuildAction.labelResFor(QuickBuildTone.ERROR))
			.isEqualTo(R.string.quick_build_action_label)
	}

	/**
	 * Only BUILDING makes a tap cancel (QuickBuildAction.execAction keys off exactly this), so
	 * it is also the only tone allowed to claim the cancel label - a state with nothing to
	 * cancel must not offer to.
	 */
	@Test
	fun `only the building tone offers to cancel`() {
		QuickBuildTone.entries
			.filter { it != QuickBuildTone.BUILDING }
			.forEach { tone ->
				assertThat(QuickBuildAction.labelResFor(tone))
					.isNotEqualTo(R.string.title_cancel_build)
			}
	}

	@Test
	fun `a standard build greys the bolt out`() {
		// A tap that cannot succeed is worse than a button that says so: the tap used to stage
		// into the user's project and burn a baseline generation before the refusal, and the
		// refusal then read as "setup failed".
		QuickBuildTone.entries
			.filter { it != QuickBuildTone.BUILDING }
			.forEach { tone ->
				assertThat(QuickBuildAction.blockedByStandardBuild(tone, standardBuildInProgress = true))
					.isTrue()
			}
	}

	@Test
	fun `the stop affordance stays tappable while a quick build runs`() {
		// BUILDING means the button IS the stop button. Greying it would strand the user in a
		// build they asked to cancel - and a standard build cannot be running then anyway,
		// since the two share the one Gradle slot.
		assertThat(
			QuickBuildAction.blockedByStandardBuild(
				QuickBuildTone.BUILDING,
				standardBuildInProgress = true,
			),
		).isFalse()
	}

	@Test
	fun `nothing is greyed out when no standard build is running`() {
		QuickBuildTone.entries.forEach { tone ->
			assertThat(QuickBuildAction.blockedByStandardBuild(tone, standardBuildInProgress = false))
				.isFalse()
		}
	}

	@Test
	fun `a release variant greys the bolt out and says why`() {
		// ADFA-6574: Quick Build only builds debuggable variants, so the button says so before
		// the tap instead of refusing after it.
		QuickBuildTone.entries
			.filter { it != QuickBuildTone.BUILDING }
			.forEach { tone ->
				listOf("release", "freeRelease").forEach { variant ->
					assertThat(QuickBuildAction.unsupportedProjectMessage(tone, isPluginProject = false, variantName = variant))
						.isEqualTo(R.string.quick_build_non_debuggable_variant)
				}
			}
	}

	@Test
	fun `a plugin project greys the bolt out and says why`() {
		assertThat(
			QuickBuildAction.unsupportedProjectMessage(QuickBuildTone.READY, isPluginProject = true, variantName = "debug"),
		).isEqualTo(R.string.quick_build_unsupported_plugin_project)
	}

	@Test
	fun `a debug variant of an app project leaves the bolt enabled`() {
		QuickBuildTone.entries.forEach { tone ->
			listOf("debug", "freeDebug").forEach { variant ->
				assertThat(QuickBuildAction.unsupportedProjectMessage(tone, isPluginProject = false, variantName = variant))
					.isNull()
			}
		}
	}

	@Test
	fun `an unknown variant leaves the bolt enabled`() {
		// Mid-sync the project model has no selection to read; the tap itself waits for the model.
		assertThat(
			QuickBuildAction.unsupportedProjectMessage(QuickBuildTone.READY, isPluginProject = false, variantName = null),
		).isNull()
	}

	@Test
	fun `the stop affordance stays tappable after a switch to release`() {
		assertThat(
			QuickBuildAction.unsupportedProjectMessage(QuickBuildTone.BUILDING, isPluginProject = false, variantName = "release"),
		).isNull()
	}
}
