"""The phones, with any app that speaks this: SPEC.md, Phones.

Each order comes signed with a key that never leaves the phone.

A phone holds no Home Assistant token: whoever took one could run any action without a fingerprint.
"""

from __future__ import annotations

import asyncio
import base64
from collections.abc import Mapping
import hashlib
import hmac
from http import HTTPStatus
import json
import logging
import secrets
import time
from typing import Any

from aiohttp import web
from cryptography.exceptions import InvalidSignature, UnsupportedAlgorithm
from cryptography.hazmat.primitives import hashes
from cryptography.hazmat.primitives.asymmetric import ec
from cryptography.hazmat.primitives.serialization import load_der_public_key
import probatio

from homeassistant.components.http import HomeAssistantView
from homeassistant.config_entries import ConfigEntry, ConfigFlowResult, ConfigSubentry, OptionsFlow
from homeassistant.core import HomeAssistant, callback
from homeassistant.helpers.selector import (
    SelectOptionDict,
    SelectSelector,
    SelectSelectorConfig,
    SelectSelectorMode,
)

from .enrollment import DOMAIN, EnrollmentRegistry
from .house import (
    CONF_BIOMETRIC,
    CONF_CONFIRM_ENTITY,
    CONF_KIND,
    CONF_SKIP_IF_DONE,
    KIND_MOBILE,
    MAX_CONFIRM_SECONDS,
    async_run_action,
    describe,
    house_actions,
)

_LOGGER = logging.getLogger(__name__)

CONF_MOBILE_ID = "mobile_id"
CONF_ACTIONS = "actions"
KEY_DEVICE = "device"
KEY_BIOMETRIC = "biometric"
CONF_KEYS = "keys"
CONF_COMPONENTS = "components"
# What an app can say it shows, and so what its phone is asked about here. An app may know more.
COMPONENT_BUTTONS = "buttons"

EVENT_ACTION = f"{DOMAIN}_action"
CHALLENGE_LIFETIME = 30.0
# Nothing a phone sends is longer, and the endpoint reads it before knowing who sends it.
MAX_BODY = 4096


class Refused(Exception):
    """Why an order is not obeyed. The phone gets the reason, never which check of a signature."""

    def __init__(self, reason: str, status: HTTPStatus = HTTPStatus.FORBIDDEN) -> None:
        super().__init__(reason)
        self.reason = reason
        self.status = status


NOT_SIGNED = "not_signed"


def _decode(text: Any) -> bytes:
    if not isinstance(text, str):
        raise Refused("malformed", HTTPStatus.BAD_REQUEST)
    try:
        return base64.b64decode(text, validate=True)
    except ValueError as err:
        raise Refused("malformed", HTTPStatus.BAD_REQUEST) from err


def _public_key(encoded: Any) -> ec.EllipticCurvePublicKey:
    try:
        key = load_der_public_key(_decode(encoded))
    except (ValueError, UnsupportedAlgorithm) as err:
        raise Refused("malformed", HTTPStatus.BAD_REQUEST) from err
    if not isinstance(key, ec.EllipticCurvePublicKey) or not isinstance(key.curve, ec.SECP256R1):
        raise Refused("malformed", HTTPStatus.BAD_REQUEST)
    return key


class Orders:
    """The challenges given and the orders already obeyed.

    A challenge is its own proof, so giving them away costs no memory. The same order sent again,
    as over a second route, gets the first one's answer instead of running twice.
    """

    def __init__(self, hass: HomeAssistant) -> None:
        self._hass = hass
        self._secret = secrets.token_bytes(32)
        self._obeyed: dict[str, tuple[float, str, asyncio.Task[dict[str, Any]]]] = {}
        self._running: dict[str, asyncio.Task[str]] = {}

    def challenge(self) -> str:
        body = f"{time.monotonic() + CHALLENGE_LIFETIME:.3f}-{secrets.token_urlsafe(16)}"
        return f"{body}~{self._seal(body)}"

    def _seal(self, body: str) -> str:
        return hmac.new(self._secret, body.encode(), hashlib.sha256).hexdigest()

    def _is_fresh(self, challenge: str) -> bool:
        body, _, seal = challenge.rpartition("~")
        return hmac.compare_digest(
            seal.encode(), self._seal(body).encode()
        ) and time.monotonic() < float(body.partition("-")[0])

    async def obey(self, envelope: Mapping[str, Any]) -> dict[str, Any]:
        entry, order, key = self._verified(envelope)
        challenge = order.get("challenge")
        if not isinstance(challenge, str) or not challenge.isascii():
            raise Refused("malformed", HTTPStatus.BAD_REQUEST)
        now = time.monotonic()
        self._obeyed = {c: known for c, known in self._obeyed.items() if known[0] > now}
        if (known := self._obeyed.get(challenge)) is not None:
            _, payload, task = known
            if payload != envelope["payload"]:
                raise Refused("used_challenge")
        else:
            if not self._is_fresh(challenge):
                raise Refused("old_challenge")
            task = self._hass.async_create_task(self._answer(entry, order, key))
            forget = now + CHALLENGE_LIFETIME + MAX_CONFIRM_SECONDS
            self._obeyed[challenge] = (forget, envelope["payload"], task)
        # The phone may lose its connection halfway: the action, and who else asks, go on.
        return await asyncio.shield(task)

    def _verified(self, envelope: Mapping[str, Any]) -> tuple[ConfigEntry, dict[str, Any], str]:
        payload, signature = _decode(envelope.get("payload")), _decode(envelope.get("signature"))
        try:
            order = json.loads(payload)
        except ValueError as err:
            raise Refused("malformed", HTTPStatus.BAD_REQUEST) from err
        if not isinstance(order, dict):
            raise Refused("malformed", HTTPStatus.BAD_REQUEST)
        key = order.get("key")
        entry = next(
            (
                entry
                for entry in self._hass.config_entries.async_entries(DOMAIN, include_disabled=False)
                if entry.data.get(CONF_KIND) == KIND_MOBILE
                and entry.data[CONF_MOBILE_ID] == order.get("mobile")
            ),
            None,
        )
        if entry is None or key not in (KEY_DEVICE, KEY_BIOMETRIC):
            raise Refused(NOT_SIGNED, HTTPStatus.UNAUTHORIZED)
        try:
            _public_key(entry.data[CONF_KEYS][key]).verify(
                signature, payload, ec.ECDSA(hashes.SHA256())
            )
        except InvalidSignature as err:
            _LOGGER.warning("%s: an order came with a wrong signature", entry.title)
            raise Refused(NOT_SIGNED, HTTPStatus.UNAUTHORIZED) from err
        return entry, order, key

    async def _answer(self, entry: ConfigEntry, order: dict[str, Any], key: str) -> dict[str, Any]:
        actions = {
            action_id: action
            for action_id, action in house_actions(self._hass).items()
            if action_id in entry.options.get(CONF_ACTIONS, [])
        }
        if order.get("order") == "config":
            given = entry.options.get(CONF_ACTIONS, [])
            return {
                "name": entry.title,
                "buttons": [describe(self._hass, actions[a]) for a in given if a in actions],
            }
        if order.get("order") != "run":
            raise Refused("unknown_order", HTTPStatus.BAD_REQUEST)
        action = actions.get(str(order.get("action")))
        if action is None:
            raise Refused("not_yours")
        if action.data[CONF_BIOMETRIC] and key != KEY_BIOMETRIC:
            raise Refused("biometric_required")
        result = await self._run(action)
        _LOGGER.info("%s: %s, %s", entry.title, action.title, result)
        self._hass.bus.async_fire(
            EVENT_ACTION, {"mobile": entry.title, "action": action.title, "result": result}
        )
        return {"result": result, "button": describe(self._hass, action)}

    async def _run(self, action: ConfigSubentry) -> str:
        """Until its sensor sees it, a gate that is opening is not open: whoever asks joins in."""
        if not (action.data.get(CONF_CONFIRM_ENTITY) and action.data[CONF_SKIP_IF_DONE]):
            return await async_run_action(self._hass, action)
        action_id = action.subentry_id
        if (task := self._running.get(action_id)) is None:
            task = self._hass.async_create_task(async_run_action(self._hass, action))
            self._running[action_id] = task
            task.add_done_callback(lambda _: self._running.pop(action_id))
        return await asyncio.shield(task)


async def _body(request: web.Request) -> dict[str, Any]:
    raw = b""
    # With bad coverage it comes in pieces.
    async for piece in request.content.iter_any():
        raw += piece
        if len(raw) > MAX_BODY:
            break
    try:
        body = json.loads(raw) if len(raw) <= MAX_BODY else None
    except ValueError:
        body = None
    if not isinstance(body, dict):
        raise Refused("malformed", HTTPStatus.BAD_REQUEST)
    return body


class MobileView(HomeAssistantView):
    """Where a phone gets a challenge and sends its signed orders: its signature is its login."""

    url = "/api/marc2d/mobile"
    name = "api:marc2d:mobile"
    requires_auth = False

    def __init__(self, orders: Orders) -> None:
        self._orders = orders

    async def get(self, request: web.Request) -> web.Response:
        return self.json({"challenge": self._orders.challenge()})

    async def post(self, request: web.Request) -> web.Response:
        try:
            return self.json(await self._orders.obey(await _body(request)))
        except Refused as err:
            return self.json({"refused": err.reason}, err.status)


class MobileEnrollView(HomeAssistantView):
    """Where a phone being added exchanges its code for its place, leaving its public keys."""

    url = "/api/marc2d/mobile/enroll"
    name = "api:marc2d:mobile:enroll"
    requires_auth = False

    def __init__(self, registry: EnrollmentRegistry) -> None:
        self._registry = registry

    async def post(self, request: web.Request) -> web.Response:
        try:
            body = await _body(request)
            keys = {name: body.get(name) for name in (KEY_DEVICE, KEY_BIOMETRIC)}
            if len({_public_key(key).public_numbers() for key in keys.values()}) != len(keys):
                raise Refused("same_key", HTTPStatus.BAD_REQUEST)
            components = body.get("components")
            if not isinstance(components, list) or not all(isinstance(c, str) for c in components):
                raise Refused("malformed", HTTPStatus.BAD_REQUEST)
            enrollment = self._registry.redeem_mobile(body.get("code"), keys, components)
        except Refused as err:
            return self.json({"refused": err.reason}, err.status)
        if enrollment is None:
            return self.json({"refused": "wrong_code"}, HTTPStatus.UNAUTHORIZED)
        return self.json({"mobile": enrollment.mobile_id, "name": enrollment.panel})


@callback
def async_register_mobile(hass: HomeAssistant, registry: EnrollmentRegistry) -> None:
    hass.http.register_view(MobileView(Orders(hass)))
    hass.http.register_view(MobileEnrollView(registry))


class MobileOptionsFlow(OptionsFlow):
    """Which actions a phone gets, in the order it shows them."""

    async def async_step_init(self, user_input: dict[str, Any] | None = None) -> ConfigFlowResult:
        return await self.async_step_buttons()

    async def async_step_buttons(
        self, user_input: dict[str, Any] | None = None
    ) -> ConfigFlowResult:
        if user_input is not None:
            return self.async_create_entry(data=user_input)
        if COMPONENT_BUTTONS not in self.config_entry.data[CONF_COMPONENTS]:
            return self.async_abort(reason="no_components")
        actions = house_actions(self.hass)
        if not actions:
            return self.async_abort(reason="no_actions")
        given = [a for a in self.config_entry.options.get(CONF_ACTIONS, []) if a in actions]
        options = [SelectOptionDict(value=a, label=s.title) for a, s in actions.items()]
        return self.async_show_form(
            step_id="buttons",
            data_schema=probatio.Schema(
                {
                    probatio.Required(CONF_ACTIONS, default=given): SelectSelector(
                        SelectSelectorConfig(
                            options=options, multiple=True, mode=SelectSelectorMode.DROPDOWN
                        )
                    )
                }
            ),
        )
