package com.harit.botlab;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;

import org.springframework.stereotype.Service;

/**
 * Generates and verifies 3x3 image-selection challenges using local SVG tiles.
 * Tiles are served by shuffled slot index (0..8) rather than category filename
 * so automated bots cannot read the answer from image URLs or alt attributes.
 */
@Service
public class ImageChallengeService {

	public record Tile(int slot, String category, String resourcePath) {
	}

	public record ImageChallenge(String targetCategory, String targetPrompt, List<Tile> tiles) {
	}

	private record CategorySpec(String category, String prompt, List<String> resourcePaths) {
	}

	private static final List<CategorySpec> CATEGORIES = List.of(
			new CategorySpec("cat", "cats", List.of(
					"challenges/cat-1.svg",
					"challenges/cat-2.svg",
					"challenges/cat-3.svg")),
			new CategorySpec("car", "cars", List.of(
					"challenges/car-1.svg",
					"challenges/car-2.svg",
					"challenges/car-3.svg")),
			new CategorySpec("tree", "trees", List.of(
					"challenges/tree-1.svg",
					"challenges/tree-2.svg",
					"challenges/tree-3.svg"))
	);

	public ImageChallenge createChallenge() {
		CategorySpec target = CATEGORIES.get(ThreadLocalRandom.current().nextInt(CATEGORIES.size()));

		List<Tile> unshuffled = new ArrayList<>(9);
		for (CategorySpec spec : CATEGORIES) {
			for (String path : spec.resourcePaths()) {
				unshuffled.add(new Tile(-1, spec.category(), path));
			}
		}
		Collections.shuffle(unshuffled, ThreadLocalRandom.current());

		List<Tile> tiles = new ArrayList<>(9);
		for (int i = 0; i < unshuffled.size(); i++) {
			Tile raw = unshuffled.get(i);
			tiles.add(new Tile(i, raw.category(), raw.resourcePath()));
		}
		return new ImageChallenge(target.category(), target.prompt(), List.copyOf(tiles));
	}

	public boolean verifySelection(ImageChallenge challenge, List<Integer> selectedSlots) {
		if (challenge == null || selectedSlots == null) {
			return false;
		}
		Set<Integer> expected = new HashSet<>();
		for (Tile tile : challenge.tiles()) {
			if (challenge.targetCategory().equals(tile.category())) {
				expected.add(tile.slot());
			}
		}
		Set<Integer> actual = new HashSet<>(selectedSlots);
		return !expected.isEmpty() && expected.equals(actual);
	}

}
