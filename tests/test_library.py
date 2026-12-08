from telly import library
from telly.library import sort_name


def test_titles_sort_past_a_leading_article():
    names = ["The Thing", "Toy Story", "The Angry Birds Movie", "A Clockwork Orange", "Alien"]
    assert sorted(names, key=sort_name) == [
        "Alien", "The Angry Birds Movie", "A Clockwork Orange", "The Thing", "Toy Story"]


def test_a_season_aired_in_a_year_or_a_span():
    assert library._years(["2008-01-20", "2008-03-09"]) == "2008"
    assert library._years(["2009-03-08", "2008-09-01", ""]) == "2008–2009"
    assert library._years(["", ""]) == ""
