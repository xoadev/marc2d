"""A hunt: HA asks a panel for a picture of whoever passes, and only that panel can give it."""

import base64

import pytest

from homeassistant.core import HomeAssistant
from homeassistant.exceptions import ServiceValidationError

from .conftest import connect_panel

DOMAIN = "marc2d"
IMAGE = "image.kitchen_hunt"
JPEG = b"\xff\xd8\xff\xe0 a picture \xff\xd9"


async def hunt(hass: HomeAssistant, entry, **data) -> None:
    await hass.services.async_call(
        DOMAIN, "hunt", {"config_entry_id": entry.entry_id, **data}, blocking=True
    )


def hunt_events(hass: HomeAssistant) -> list:
    events: list = []
    hass.bus.async_listen(f"{DOMAIN}_hunt", events.append)
    return events


async def test_the_panel_is_asked_and_its_picture_reaches_ha(hass, entry, hass_ws_client) -> None:
    client, _ = await connect_panel(hass, entry, hass_ws_client)
    events = hunt_events(hass)

    await hunt(hass, entry, target="person")
    assert (await client.receive_json())["event"] == {
        "kind": "hunt",
        "target": "person",
        "seconds": 120,
    }

    photo = base64.b64encode(JPEG).decode()
    await client.send_json({"id": 2, "type": "marc2d/hunt", "result": "found", "photo": photo})
    assert (await client.receive_json())["success"] is True
    await hass.async_block_till_done()

    assert events[0].data["result"] == "found"
    assert events[0].data["target"] == "person"
    assert events[0].data["entity_id"] == IMAGE
    assert events[0].data["device_id"] is not None
    assert hass.states.get(IMAGE).state != "unavailable"
    image = hass.data["image"].get_entity(IMAGE)
    assert await image.async_image() == JPEG


async def test_a_hunt_that_finds_nothing_keeps_the_last_picture(
    hass, entry, hass_ws_client
) -> None:
    client, _ = await connect_panel(hass, entry, hass_ws_client)
    events = hunt_events(hass)

    await hunt(hass, entry, target="face", timeout=30)
    assert (await client.receive_json())["event"]["seconds"] == 30
    await client.send_json({"id": 2, "type": "marc2d/hunt", "result": "timeout"})
    assert (await client.receive_json())["success"] is True
    await hass.async_block_till_done()

    assert events[0].data["result"] == "timeout"
    assert events[0].data["target"] == "face"
    assert hass.states.get(IMAGE).state == "unavailable"


async def test_another_user_cannot_give_a_panels_picture(hass, entry, hass_ws_client) -> None:
    owner = await hass_ws_client(hass)
    photo = base64.b64encode(JPEG).decode()
    await owner.send_json({"id": 1, "type": "marc2d/hunt", "result": "found", "photo": photo})
    answer = await owner.receive_json()
    assert answer["success"] is False
    assert answer["error"]["code"] == "not_found"
    assert hass.states.get(IMAGE).state == "unavailable"


@pytest.mark.parametrize("photo", [None, "not base64!", base64.b64encode(b"GIF89a").decode()])
async def test_found_needs_a_jpeg(hass, entry, hass_ws_client, photo) -> None:
    client, _ = await connect_panel(hass, entry, hass_ws_client)
    message = {"id": 2, "type": "marc2d/hunt", "result": "found"}
    if photo is not None:
        message["photo"] = photo
    await client.send_json(message)
    answer = await client.receive_json()
    assert answer["success"] is False
    assert answer["error"]["code"] == "invalid_format"


async def test_a_panel_away_cannot_hunt(hass, entry) -> None:
    with pytest.raises(ServiceValidationError, match="not connected"):
        await hunt(hass, entry, target="person")


async def test_the_target_and_timeout_are_checked(hass, entry, hass_ws_client) -> None:
    await connect_panel(hass, entry, hass_ws_client)
    with pytest.raises(Exception, match="value must be one of"):
        await hunt(hass, entry, target="cat")
    with pytest.raises(Exception, match="value must be at most"):
        await hunt(hass, entry, target="person", timeout=3600)
