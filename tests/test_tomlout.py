import tomllib

from helpers import EXAMPLE

from telly.channels import parse
from telly.tomlout import dump


def test_the_example_round_trips():
    data = tomllib.loads(EXAMPLE.read_text())
    again = tomllib.loads(dump(data))
    assert again == data
    assert parse(again).channels == parse(data).channels


def test_awkward_strings_survive():
    data = {"channel": [{"number": 1, "name": 'Say "hi" \\ — café\n',
                         "sources": [{"series": ["Bob's Burgers", "RTÉ"]}]}]}
    assert tomllib.loads(dump(data)) == data
