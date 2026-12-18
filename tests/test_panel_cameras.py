"""Another panel's camera reaches a panel as RTSP, which it plays itself instead of HA's MJPEG."""

import asyncio

import pytest
from pytest_homeassistant_custom_component.common import MockConfigEntry

from custom_components.marc2d.enrollment import DOMAIN
from custom_components.marc2d.panel_hub import KEY_ADDRESS, get_hub
from homeassistant.core import HomeAssistant
from homeassistant.helpers import entity_registry as er

from .conftest import connect_panel

HALL_ADDRESS = "192.0.2.31"


@pytest.fixture
def entry_options() -> dict:
    return {
        "cameras": [
            {"entity": "camera.hall_camera", "name": "Hall"},
            {"entity": "camera.door", "name": "Door"},
        ]
    }


async def add_hall_panel(hass: HomeAssistant) -> MockConfigEntry:
    """A second panel that publishes its camera, at a known address."""
    user = await hass.auth.async_create_user("marc2d Hall", group_ids=["system-users"])
    hall = MockConfigEntry(
        domain=DOMAIN,
        title="Hall",
        data={"panel": "Hall", "user_id": user.id},
        options={"features": {"rtsp": True}, "rtsp_password": "hall-password"},
    )
    hall.add_to_hass(hass)
    get_hub(hass, hall.entry_id).report({KEY_ADDRESS: HALL_ADDRESS})
    assert await hass.config_entries.async_setup(hall.entry_id)
    await hass.async_block_till_done()
    return hall


def hall_camera(hass: HomeAssistant, hall: MockConfigEntry) -> str:
    entity_id = er.async_get(hass).async_get_entity_id("camera", DOMAIN, f"{hall.entry_id}_camera")
    assert entity_id is not None
    return entity_id


async def test_another_panels_camera_comes_with_its_stream(hass, entry, hass_ws_client) -> None:
    hall = await add_hall_panel(hass)
    cameras = [
        {"entity": hall_camera(hass, hall), "name": "Hall"},
        {"entity": "camera.door", "name": "Door"},
    ]
    hass.config_entries.async_update_entry(entry, options={"cameras": cameras})
    await hass.async_block_till_done()

    _, events = await connect_panel(hass, entry, hass_ws_client)

    hall_config, door = events[0]["config"]["cameras"]
    assert hall_config["rtsp"] == f"rtsp://marc2d:hall-password@{HALL_ADDRESS}:8554/camera"
    assert "rtsp" not in door


async def test_a_panel_without_an_address_leaves_its_camera_to_ha(
    hass, entry, hass_ws_client
) -> None:
    hall = await add_hall_panel(hass)
    get_hub(hass, hall.entry_id).values.pop(KEY_ADDRESS)
    cameras = [{"entity": hall_camera(hass, hall), "name": "Hall"}]
    hass.config_entries.async_update_entry(entry, options={"cameras": cameras})
    await hass.async_block_till_done()

    _, events = await connect_panel(hass, entry, hass_ws_client)

    assert "rtsp" not in events[0]["config"]["cameras"][0]


async def test_a_panel_that_moves_sends_its_new_stream_to_those_watching(
    hass, entry, hass_ws_client
) -> None:
    hall = await add_hall_panel(hass)
    cameras = [{"entity": hall_camera(hass, hall), "name": "Hall"}]
    hass.config_entries.async_update_entry(entry, options={"cameras": cameras})
    await hass.async_block_till_done()
    client, _ = await connect_panel(hass, entry, hass_ws_client)

    get_hub(hass, hall.entry_id).report({KEY_ADDRESS: "192.0.2.32"})

    event = (await asyncio.wait_for(client.receive_json(), timeout=5))["event"]
    assert event["kind"] == "config"
    assert event["config"]["cameras"][0]["rtsp"].endswith("@192.0.2.32:8554/camera")
