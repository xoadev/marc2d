"""The panel's camera, which it only turns on while someone is watching."""

from __future__ import annotations

import ipaddress
from urllib.parse import quote

from homeassistant.components.camera import Camera, CameraEntityFeature
from homeassistant.config_entries import ConfigEntry
from homeassistant.core import HomeAssistant, callback
from homeassistant.helpers import entity_registry as er
from homeassistant.helpers.entity_platform import AddEntitiesCallback

from .enrollment import DOMAIN
from .entity import PanelEntity
from .panel_config import RTSP_PATH, RTSP_PORT, RTSP_USER, rtsp_password
from .panel_hub import DATA_HUBS, KEY_ADDRESS, KEY_CAMERA, PanelHub, get_hub


def stream_url(address: str, password: str) -> str:
    return f"rtsp://{RTSP_USER}:{quote(password, safe='')}@{address}:{RTSP_PORT}{RTSP_PATH}"


def panel_address(hub: PanelHub) -> str | None:
    """The panel's IPv4 address: it ends up in a URL, so it has to be one."""
    address = hub.values.get(KEY_ADDRESS)
    if not isinstance(address, str):
        return None
    try:
        return str(ipaddress.IPv4Address(address))
    except ValueError:
        return None


def panel_stream(hass: HomeAssistant, entity_id: str) -> str | None:
    """The RTSP URL of another panel's camera, so that a panel plays it itself.

    Through HA it would be MJPEG, one picture per key frame: every two seconds.
    """
    entity = er.async_get(hass).async_get(entity_id)
    if entity is None or entity.platform != DOMAIN or entity.domain != "camera":
        return None
    entry = hass.config_entries.async_get_entry(entity.config_entry_id or "")
    hub = hass.data.get(DATA_HUBS, {}).get(entity.config_entry_id)
    password = rtsp_password(entry.options) if entry else None
    address = panel_address(hub) if hub else None
    return stream_url(address, password) if address and password else None


async def async_setup_entry(
    hass: HomeAssistant, entry: ConfigEntry, add_entities: AddEntitiesCallback
) -> None:
    if password := rtsp_password(entry.options):
        add_entities([PanelCamera(entry, get_hub(hass, entry.entry_id), password)])


class PanelCamera(PanelEntity, Camera):
    """A standard RTSP stream: whoever opens it is what turns the camera on."""

    _attr_name = "Camera"
    _attr_supported_features = CameraEntityFeature.STREAM

    def __init__(self, entry: ConfigEntry, hub: PanelHub, password: str) -> None:
        PanelEntity.__init__(self, entry, hub, KEY_CAMERA)
        Camera.__init__(self)
        self._password = password
        self._url = self._current_url()

    @property
    def available(self) -> bool:
        return super().available and self._url is not None

    async def stream_source(self) -> str | None:
        return self._url

    async def async_camera_image(
        self, width: int | None = None, height: int | None = None
    ) -> bytes | None:
        """Take it from the stream, as a new connection per picture would restart the camera.

        It waits for a key frame: with the camera off, there is nothing yet to take it from.
        """
        stream = await self.async_create_stream()
        if stream is None:
            return None
        return await stream.async_get_image(width, height, wait_for_next_keyframe=True)

    async def async_added_to_hass(self) -> None:
        await super().async_added_to_hass()
        self.async_on_remove(self._hub.add_listener(self._follow_address, (KEY_ADDRESS,)))

    def _current_url(self) -> str | None:
        address = panel_address(self._hub)
        return stream_url(address, self._password) if address else None

    @callback
    def _follow_address(self) -> None:
        url = self._current_url()
        if url == self._url:
            return
        self._url = url
        # A running stream keeps its URL until it is told otherwise.
        if url and self.stream:
            self.stream.update_source(url)
        self.async_write_ha_state()
