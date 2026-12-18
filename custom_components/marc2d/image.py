"""The picture a panel took on its last hunt."""

from __future__ import annotations

from homeassistant.components.image import ImageEntity
from homeassistant.config_entries import ConfigEntry
from homeassistant.core import HomeAssistant, callback
from homeassistant.helpers.entity_platform import AddEntitiesCallback
from homeassistant.util import dt as dt_util

from .entity import PanelEntity
from .panel_hub import KEY_HUNT, PanelHub, get_hub


async def async_setup_entry(
    hass: HomeAssistant, entry: ConfigEntry, add_entities: AddEntitiesCallback
) -> None:
    add_entities([PanelHuntImage(hass, entry, get_hub(hass, entry.entry_id))])


class PanelHuntImage(PanelEntity, ImageEntity):
    """Kept in memory: a restart of HA forgets it, as nothing asked for it to be stored."""

    _attr_name = "Hunt"
    _attr_content_type = "image/jpeg"

    def __init__(self, hass: HomeAssistant, entry: ConfigEntry, hub: PanelHub) -> None:
        PanelEntity.__init__(self, entry, hub, KEY_HUNT)
        ImageEntity.__init__(self, hass)

    @property
    def available(self) -> bool:
        """Its picture is there whether or not the panel is connected now."""
        return self._hub.hunt_photo is not None

    async def async_added_to_hass(self) -> None:
        await super().async_added_to_hass()
        self.async_on_remove(self._hub.add_listener(self._new_photo, (KEY_HUNT,)))

    @callback
    def _new_photo(self) -> None:
        self._attr_image_last_updated = dt_util.utcnow()
        self.async_write_ha_state()

    async def async_image(self) -> bytes | None:
        return self._hub.hunt_photo
