"""The actions of the house, such as opening a door: defined once, for whichever phones get them."""

from __future__ import annotations

import asyncio
from collections.abc import Mapping
import logging
from typing import Any

import probatio

from homeassistant.config_entries import (
    ConfigEntry,
    ConfigSubentry,
    ConfigSubentryFlow,
    SubentryFlowResult,
)
from homeassistant.const import CONF_ICON, CONF_NAME
from homeassistant.core import (
    Context,
    Event,
    EventStateChangedData,
    HomeAssistant,
    callback,
)
from homeassistant.exceptions import HomeAssistantError
from homeassistant.helpers import config_validation as cv
from homeassistant.helpers import entity_registry as er
from homeassistant.helpers.event import async_track_state_change_event
from homeassistant.helpers.script import Script, async_validate_actions_config
from homeassistant.helpers.selector import (
    ActionSelector,
    BooleanSelector,
    EntitySelector,
    IconSelector,
    NumberSelector,
    NumberSelectorConfig,
    NumberSelectorMode,
    TextSelector,
)
from homeassistant.helpers.translation import async_translate_state

from .enrollment import DOMAIN

_LOGGER = logging.getLogger(__name__)

CONF_KIND = "kind"
KIND_HOUSE = "house"
KIND_MOBILE = "mobile"
SUBENTRY_ACTION = "action"

CONF_SEQUENCE = "sequence"
CONF_CONFIRM_ENTITY = "confirm_entity"
CONF_CONFIRM_STATE = "confirm_state"
CONF_CONFIRM_SECONDS = "confirm_seconds"
CONF_SKIP_IF_DONE = "skip_if_done"
CONF_BIOMETRIC = "biometric"

DEFAULT_CONFIRM_SECONDS = 20
MAX_CONFIRM_SECONDS = 60

# How an action ended. "unconfirmed" is not a failure: it was sent, and its sensor said nothing.
RESULT_DONE = "done"
RESULT_ALREADY = "already"
RESULT_SENT = "sent"
RESULT_UNCONFIRMED = "unconfirmed"
RESULT_FAILED = "failed"


def is_panel(entry: ConfigEntry) -> bool:
    return CONF_KIND not in entry.data


@callback
def house_actions(hass: HomeAssistant) -> dict[str, ConfigSubentry]:
    return {
        subentry.subentry_id: subentry
        for entry in hass.config_entries.async_entries(DOMAIN)
        if entry.data.get(CONF_KIND) == KIND_HOUSE
        for subentry in entry.subentries.values()
        if subentry.subentry_type == SUBENTRY_ACTION
    }


@callback
def describe(hass: HomeAssistant, action: ConfigSubentry) -> dict[str, Any]:
    """What a phone shows of an action: never what it runs nor its entities."""
    data = action.data
    button: dict[str, Any] = {
        "id": action.subentry_id,
        "name": action.title,
        "icon": data.get(CONF_ICON),
        "biometric": data[CONF_BIOMETRIC],
    }
    entity_id = data.get(CONF_CONFIRM_ENTITY)
    if entity_id and (state := hass.states.get(entity_id)) is not None:
        registered = er.async_get(hass).async_get(entity_id)
        button["state"] = {
            "text": async_translate_state(
                hass,
                state.state,
                state.domain,
                registered.platform if registered else None,
                registered.translation_key if registered else None,
                state.attributes.get("device_class"),
            ),
            "done": state.state == data.get(CONF_CONFIRM_STATE),
            "since": state.last_changed.isoformat(),
        }
    return button


async def async_run_action(hass: HomeAssistant, action: ConfigSubentry) -> str:
    """Run it and say how it ended, by its sensor if it has one."""
    data = action.data
    entity_id = data.get(CONF_CONFIRM_ENTITY)
    expected = data.get(CONF_CONFIRM_STATE)
    confirmed = asyncio.Event()

    @callback
    def changed(event: Event[EventStateChangedData]) -> None:
        if (state := event.data["new_state"]) is not None and state.state == expected:
            confirmed.set()

    if entity_id and data[CONF_SKIP_IF_DONE] and hass.states.is_state(entity_id, expected):
        return RESULT_ALREADY
    # Listening before running: a fast door may say it is open before its action returns.
    stop = async_track_state_change_event(hass, [entity_id] if entity_id else [], changed)
    try:
        sequence = await async_validate_actions_config(hass, cv.SCRIPT_SCHEMA(data[CONF_SEQUENCE]))
        await Script(hass, sequence, action.title, DOMAIN).async_run(context=Context())
        if not entity_id:
            return RESULT_SENT
        async with asyncio.timeout(data[CONF_CONFIRM_SECONDS]):
            await confirmed.wait()
    except TimeoutError:
        return RESULT_UNCONFIRMED
    except (HomeAssistantError, probatio.Invalid) as err:
        _LOGGER.warning("%s could not run: %s", action.title, err)
        return RESULT_FAILED
    finally:
        stop()
    return RESULT_DONE


ACTION_SCHEMA = probatio.Schema(
    {
        probatio.Required(CONF_NAME): TextSelector(),
        probatio.Optional(CONF_ICON): IconSelector(),
        probatio.Required(CONF_SEQUENCE): ActionSelector(),
        probatio.Optional(CONF_CONFIRM_ENTITY): EntitySelector(),
        probatio.Optional(CONF_CONFIRM_STATE): TextSelector(),
        probatio.Required(CONF_CONFIRM_SECONDS, default=DEFAULT_CONFIRM_SECONDS): NumberSelector(
            NumberSelectorConfig(
                min=1,
                max=MAX_CONFIRM_SECONDS,
                step=1,
                mode=NumberSelectorMode.BOX,
                unit_of_measurement="s",
            )
        ),
        probatio.Required(CONF_SKIP_IF_DONE, default=True): BooleanSelector(),
        probatio.Required(CONF_BIOMETRIC, default=True): BooleanSelector(),
    }
)


class ActionFlow(ConfigSubentryFlow):
    """Add an action to the house, or change it."""

    async def async_step_user(self, user_input: dict[str, Any] | None = None) -> SubentryFlowResult:
        errors = await self._errors(user_input)
        if user_input is None or errors:
            return self._form("user", user_input or {}, errors)
        name = user_input.pop(CONF_NAME)
        return self.async_create_entry(title=name, data=user_input)

    async def async_step_reconfigure(
        self, user_input: dict[str, Any] | None = None
    ) -> SubentryFlowResult:
        action = self._get_reconfigure_subentry()
        errors = await self._errors(user_input)
        if user_input is None or errors:
            return self._form(
                "reconfigure", user_input or {CONF_NAME: action.title, **action.data}, errors
            )
        name = user_input.pop(CONF_NAME)
        return self.async_update_and_abort(self._get_entry(), action, title=name, data=user_input)

    def _form(
        self, step: str, values: Mapping[str, Any], errors: dict[str, str]
    ) -> SubentryFlowResult:
        schema = self.add_suggested_values_to_schema(ACTION_SCHEMA, values)
        return self.async_show_form(step_id=step, data_schema=schema, errors=errors)

    async def _errors(self, user_input: dict[str, Any] | None) -> dict[str, str]:
        if user_input is None:
            return {}
        if bool(user_input.get(CONF_CONFIRM_ENTITY)) != bool(user_input.get(CONF_CONFIRM_STATE)):
            return {CONF_CONFIRM_STATE: "confirm_incomplete"}
        try:
            sequence = cv.SCRIPT_SCHEMA(user_input[CONF_SEQUENCE])
            await async_validate_actions_config(self.hass, sequence)
        except probatio.Invalid, HomeAssistantError:
            return {CONF_SEQUENCE: "invalid_sequence"}
        return {} if sequence else {CONF_SEQUENCE: "invalid_sequence"}
