"""Run with: python -m unittest -v"""

import unittest

from main import Boundary, WordBox, align, build_text


def line(text, y=0):
    """Lay out a line of words, 10 px per character."""
    words, x = [], 0
    for token in text.split(" "):
        words.append(WordBox(token, x, y, 10 * len(token), 20))
        x += 10 * len(token) + 10
    return words


def events(*texts):
    """One event per second: the n-th runs from n to n + 0.9."""
    return [Boundary(text, n, n + 0.9) for n, text in enumerate(texts)]


class AlignTest(unittest.TestCase):
    def check(self, words, boundaries, expected):
        text, spans = build_text(words)
        self.assertEqual(len(spans), len(words))
        times, _ = align(text, spans, boundaries)
        for word, actual, wanted in zip(words, times, expected, strict=True):
            for a, b in zip(actual, wanted):
                self.assertAlmostEqual(a, b, places=3, msg=f"{word.text}: {times}")

    # ---- line breaks

    def test_hyphenated_line_break_is_spoken_whole(self):
        words = line("un bel exem-") + line("ple ici", 30)
        self.assertEqual(build_text(words)[0], "un bel exemple ici")
        # The two halves share the event: 4 and 3 of its 7 letters.
        cut = 2 + 0.9 * 4 / 7
        self.check(words, events("un", "bel", "exemple", "ici"),
                   [(0, 0.9), (1, 1.9), (2, cut), (cut, 2.9), (3, 3.9)])

    def test_hyphens_that_belong_to_the_word_stay(self):
        self.assertEqual(build_text(line("peut-être demain"))[0], "peut-être demain")
        self.assertEqual(
            build_text(line("y a-t-") + line("il", 30))[0], "y a-t-il")

    # ---- elisions

    def test_elision_as_one_event_or_two(self):
        words = line("où l’hiver d'ailleurs")
        self.check(words, events("où", "l'hiver", "d’ailleurs"),
                   [(0, 0.9), (1, 1.9), (2, 2.9)])
        self.check(words, events("où", "l'", "hiver", "d", "ailleurs"),
                   [(0, 0.9), (1, 2.9), (3, 4.9)])

    def test_every_elision(self):
        for prefix in ("l", "d", "qu", "j", "c", "s", "n", "m", "t", "L", "Qu", "jusqu"):
            for apostrophe in "'’ʼ":
                with self.subTest(prefix + apostrophe):
                    whole = line(f"oui {prefix}{apostrophe}arbre non")
                    self.check(whole, events("oui", f"{prefix}'arbre", "non"),
                               [(0, 0.9), (1, 1.9), (2, 2.9)])
                    parted = line(f"oui {prefix}{apostrophe} arbre non")
                    self.assertEqual(build_text(parted)[0],
                                     f"oui {prefix}{apostrophe}arbre non")
                    self.check(parted, events("oui", f"{prefix}'", "arbre", "non"),
                               [(0, 0.9), (1, 1.9), (2, 2.9), (3, 3.9)])

    # ---- letters

    def test_ligatures_and_accents(self):
        # The page uses ligatures and combining accents, the voice does not.
        words = line("Sœur ﬁdèle e\u0301te\u0301 ÇA")
        self.check(words, events("soeur", "fidèle", "été", "ça"),
                   [(0, 0.9), (1, 1.9), (2, 2.9), (3, 3.9)])

    def test_event_does_not_match_inside_a_word(self):
        # "ZZ" matches nothing; "a" must not land inside "garçon".
        self.check(line("un garçon a ri"), events("un", "ZZ", "a", "ri"),
                   [(0, 0.9), (0.9, 2), (2, 2.9), (3, 3.9)])

    def test_several_words_as_one_event(self):
        # "10 000" has 6 characters, including the space.
        self.check(line("10 000 euros"), events("10 000", "euros"),
                   [(0, 0.3), (0.45, 0.9), (1, 1.9)])

    # ---- coverage

    def test_counts_words_matched_to_an_event(self):
        def matched(words, *texts):
            return align(*build_text(words), events(*texts))[1]

        self.assertEqual(matched(line("oui — l'hiver !"), "oui", "l'", "hiver"), 2)
        self.assertEqual(matched(line("exem-") + line("ple", 30), "exemple"), 2)
        self.assertEqual(matched(line("un deux trois"), "un", "trois"), 2)
        self.assertEqual(matched(line("un deux"), "ZZ"), 0)
        self.assertEqual(matched(line("un deux")), 0)

    # ---- gaps

    def test_words_without_event_share_the_gap(self):
        self.check(line("oui — ! non"), [Boundary("oui", 0, 1), Boundary("non", 2, 3)],
                   [(0, 1), (1, 1.5), (1.5, 2), (2, 3)])

    def test_gaps_at_both_ends(self):
        self.check(line("« oui »"), [Boundary("oui", 1, 2), Boundary("ZZ", 2, 3)],
                   [(0, 1), (1, 2), (2, 3)])

    def test_no_event_matches(self):
        self.check(line("a b"), [Boundary("ZZ", 0, 4)], [(0, 2), (2, 4)])
        self.check(line("a b"), [], [(0, 0), (0, 0)])


if __name__ == "__main__":
    unittest.main()
