"""Another panel's camera reaches a panel as RTSP, which it plays itself instead of HA's MJPEG."""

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


async def test_another_panels_camera_comes_with_its_stream(hass, entry, hass_ws_client) -> None:
    hall = await add_hall_panel(hass)
    camera = er.async_get(hass).async_get_entity_id("camera", DOMAIN, f"{hall.entry_id}_camera")
    hass.config_entries.async_update_entry(
        entry, options={"cameras": [{"entity": camera, "name": "Hall"}, {"entity": "camera.door", "name": "Door"}]}
    )
    await hass.async_block_till_done()

    _, events = await connect_panel(hass, entry, hass_ws_client)

    hall_camera, door = events[0]["config"]["cameras"]
    assert hall_camera["rtsp"] == f"rtsp://marc2d:hall-password@{HALL_ADDRESS}:8554/camera"
    assert "rtsp" not in door


async def test_a_panel_without_an_address_leaves_its_camera_to_ha(hass, entry, hass_ws_client) -> None:
    hall = await add_hall_panel(hass)
    get_hub(hass, hall.entry_id).values.pop(KEY_ADDRESS)
    camera = er.async_get(hass).async_get_entity_id("camera", DOMAIN, f"{hall.entry_id}_camera")
    hass.config_entries.async_update_entry(entry, options={"cameras": [{"entity": camera, "name": "Hall"}]})
    await hass.async_block_till_done()

    _, events = await connect_panel(hass, entry, hass_ws_client)

    assert "rtsp" not in events[0]["config"]["cameras"][0]
