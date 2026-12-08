from telly import ratings


def test_canadian_and_us_ratings_share_the_ladder():
    assert ratings.level("CA-G") == ratings.level("TV-Y7") == 0
    assert ratings.level("CA-PG") == ratings.level("TV-PG") == 1
    assert ratings.level("CA-14A") == ratings.level("PG-13") == ratings.level("14+") == 2
    assert ratings.level("CA-18A") == ratings.level("TV-MA") == ratings.level("R") == 3


def test_unrated_is_left_off_a_limited_channel_unless_allowed():
    assert ratings.level("NR") is None and ratings.level(None) is None
    assert not ratings.allowed(None, "PG", allow_unrated=False)
    assert ratings.allowed(None, "PG", allow_unrated=True)
    assert ratings.allowed(None, None, allow_unrated=False)  # no limit, no question


def test_the_limit_is_inclusive():
    assert ratings.allowed("CA-PG", "PG", False)
    assert not ratings.allowed("TV-14", "PG", False)


def test_known_tells_odd_ratings_apart():
    assert ratings.known("TV-MA") and ratings.known("NR") and ratings.known(None)
    assert not ratings.known("XYZ")
