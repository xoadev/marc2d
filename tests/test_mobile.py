"""A phone, from its code to a door that opens only with its fingerprint."""

import asyncio
import base64
import json
from typing import Any
from unittest.mock import patch

from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec
import pytest
from pytest_homeassistant_custom_component.common import (
    async_capture_events,
    async_mock_service,
)

from custom_components.marc2d.enrollment import DOMAIN, MAX_FAILURES
from custom_components.marc2d.mobile import CHALLENGE_LIFETIME, EVENT_ACTION
from homeassistant.config_entries import (
    SOURCE_RECONFIGURE,
    SOURCE_USER,
    ConfigEntryDisabler,
)
from homeassistant.core import Event, HomeAssistant, callback
from homeassistant.data_entry_flow import FlowResultType
from homeassistant.helpers.script import DATA_SCRIPTS
from homeassistant.setup import async_setup_component

URL = "/api/marc2d/mobile"
ENROLL_URL = f"{URL}/enroll"
SENSOR = "binary_sensor.gate"
GATE = {
    "name": "Gate",
    "icon": "mdi:gate",
    "sequence": [{"action": "switch.turn_on", "target": {"entity_id": "switch.gate"}}],
    "confirm_entity": SENSOR,
    "confirm_state": "on",
    "confirm_seconds": 1,
    "skip_if_done": True,
    "biometric": True,
}


def public(key: ec.EllipticCurvePrivateKey) -> str:
    return base64.b64encode(
        key.public_key().public_bytes(
            serialization.Encoding.DER, serialization.PublicFormat.SubjectPublicKeyInfo
        )
    ).decode()


class Phone:
    """What the app does: ask for a challenge and sign with the key the order needs."""

    def __init__(self, client: Any) -> None:
        self.client = client
        self.keys = {name: ec.generate_private_key(ec.SECP256R1()) for name in DEVICE_KEYS}
        self.mobile = ""
        self.components = ["buttons", "something newer"]

    async def join(self, code: str) -> int:
        keys = {name: public(key) for name, key in self.keys.items()}
        body = {"code": code, "components": self.components, **keys}
        response = await self.client.post(ENROLL_URL, json=body)
        self.mobile = (await response.json()).get("mobile", "")
        return response.status

    async def challenge(self) -> str:
        return (await (await self.client.get(URL)).json())["challenge"]

    def sign(self, order: dict[str, Any], signer: str | None = None) -> dict[str, str]:
        payload = json.dumps({"mobile": self.mobile, **order}).encode()
        signature = self.keys[signer or order["key"]].sign(payload, ec.ECDSA(hashes.SHA256()))
        return {
            "payload": base64.b64encode(payload).decode(),
            "signature": base64.b64encode(signature).decode(),
        }

    async def send(self, envelope: dict[str, str]) -> tuple[int, dict[str, Any]]:
        response = await self.client.post(URL, json=envelope)
        return response.status, await response.json()

    async def order(self, key: str = "device", **order: Any) -> tuple[int, dict[str, Any]]:
        return await self.send(
            self.sign({"challenge": await self.challenge(), "key": key, **order})
        )


DEVICE_KEYS = ("device", "biometric")


async def choose(hass: HomeAssistant, step: str):
    result = await hass.config_entries.flow.async_init(DOMAIN, context={"source": SOURCE_USER})
    return await hass.config_entries.flow.async_configure(result["flow_id"], {"next_step_id": step})


async def add_action(hass: HomeAssistant, house, **changes: Any):
    result = await hass.config_entries.subentries.async_init(
        (house.entry_id, "action"), context={"source": SOURCE_USER}
    )
    fields = {k: v for k, v in (GATE | changes).items() if v is not None}
    return await hass.config_entries.subentries.async_configure(result["flow_id"], fields)


async def start_mobile(hass: HomeAssistant, name: str = "Pocket"):
    result = await choose(hass, "mobile")
    return await hass.config_entries.flow.async_configure(result["flow_id"], {"mobile": name})


@pytest.fixture
async def house(hass: HomeAssistant, enable_custom_integrations, hass_owner_user):
    hass.config.external_url = "https://home.example.com"
    assert await async_setup_component(hass, "http", {})
    return (await choose(hass, "house"))["result"]


@pytest.fixture
async def phone(hass: HomeAssistant, house, hass_client_no_auth) -> Phone:
    """A phone that has joined, with the gate among its buttons."""
    await add_action(hass, house)
    phone = Phone(await hass_client_no_auth())
    result = await start_mobile(hass)
    assert await phone.join(result["description_placeholders"]["code"]) == 200
    created = await hass.config_entries.flow.async_configure(result["flow_id"], {})
    await give(hass, created["result"], [*house.subentries])
    return phone


async def give(hass: HomeAssistant, mobile, actions: list[str]) -> None:
    result = await hass.config_entries.options.async_init(mobile.entry_id)
    await hass.config_entries.options.async_configure(result["flow_id"], {"actions": actions})
    await hass.async_block_till_done()


def gate(hass: HomeAssistant, opens: bool = True) -> list:
    """The gate's relay: its sensor follows it, unless it is stuck."""
    hass.states.async_set(SENSOR, "off", {"device_class": "opening"})
    calls = async_mock_service(hass, "switch", "turn_on")
    if opens:

        @callback
        def follow(_: Event) -> None:
            hass.loop.call_soon(hass.states.async_set, SENSOR, "on")

        hass.bus.async_listen("call_service", follow)
    return calls


def only_action(house) -> str:
    return next(iter(house.subentries))


async def test_the_phone_gets_its_buttons_and_nothing_of_the_house(hass, house, phone) -> None:
    gate(hass)
    status, body = await phone.order(order="config")
    assert status == 200
    assert body["name"] == "Pocket"
    (button,) = body["buttons"]
    assert button["id"] == only_action(house)
    assert (button["name"], button["icon"], button["biometric"]) == ("Gate", "mdi:gate", True)
    assert button["state"]["done"] is False
    assert "switch.gate" not in json.dumps(body)
    assert SENSOR not in json.dumps(body)


async def test_opens_with_the_fingerprint_and_says_the_sensor_saw_it(hass, house, phone) -> None:
    calls = gate(hass)
    events = async_capture_events(hass, EVENT_ACTION)
    status, body = await phone.order("biometric", order="run", action=only_action(house))
    assert (status, body["result"]) == (200, "done")
    assert body["button"]["state"]["done"] is True
    assert len(calls) == 1
    assert events[0].data == {"mobile": "Pocket", "action": "Gate", "result": "done"}


async def test_does_not_open_without_the_fingerprint(hass, house, phone) -> None:
    calls = gate(hass)
    order = {"order": "run", "action": only_action(house)}
    assert await phone.order(**order) == (403, {"refused": "biometric_required"})
    # Nor by saying it is the fingerprint's key and signing with the other.
    lie = phone.sign(
        {"challenge": await phone.challenge(), "key": "biometric", **order}, signer="device"
    )
    assert await phone.send(lie) == (401, {"refused": "not_signed"})
    assert not calls


async def test_the_same_order_twice_runs_once_with_one_answer(hass, house, phone) -> None:
    calls = gate(hass)
    envelope = phone.sign(
        {
            "challenge": await phone.challenge(),
            "key": "biometric",
            "order": "run",
            "action": only_action(house),
        }
    )
    first, second = await asyncio.gather(phone.send(envelope), phone.send(envelope))
    assert first == second
    assert first[1]["result"] == "done"
    assert len(calls) == 1


async def test_a_challenge_is_for_one_order_and_not_for_long(hass, house, phone) -> None:
    challenge = await phone.challenge()
    order = {"challenge": challenge, "key": "device", "order": "config"}
    assert (await phone.send(phone.sign(order)))[0] == 200
    other = phone.sign(order | {"order": "run", "action": only_action(house)})
    assert await phone.send(other) == (403, {"refused": "used_challenge"})

    late = phone.sign(order | {"challenge": await phone.challenge()})
    invented = phone.sign(order | {"challenge": "99999999.0-x~y"})
    assert await phone.send(invented) == (403, {"refused": "old_challenge"})
    now = asyncio.get_running_loop().time() + CHALLENGE_LIFETIME + 1
    with patch("custom_components.marc2d.mobile.time.monotonic", return_value=now):
        assert await phone.send(late) == (403, {"refused": "old_challenge"})


async def test_a_gate_already_open_gets_no_second_pulse(hass, house, phone) -> None:
    calls = gate(hass)
    hass.states.async_set(SENSOR, "on")
    _, body = await phone.order("biometric", order="run", action=only_action(house))
    assert body["result"] == "already"
    assert not calls


async def test_says_so_when_the_sensor_does_not_confirm(hass, house, phone) -> None:
    calls = gate(hass, opens=False)
    _, body = await phone.order("biometric", order="run", action=only_action(house))
    assert body["result"] == "unconfirmed"
    assert len(calls) == 1


async def test_an_action_that_cannot_run_fails(hass, house, phone) -> None:
    hass.states.async_set(SENSOR, "off")
    _, body = await phone.order("biometric", order="run", action=only_action(house))
    assert body["result"] == "failed"


async def test_an_action_without_a_sensor_is_only_sent(hass, house, phone) -> None:
    gate(hass)
    await add_action(
        hass, house, name="Bell", confirm_entity=None, confirm_state=None, biometric=False
    )
    bell = [*house.subentries][1]
    assert await phone.order(order="run", action=bell) == (403, {"refused": "not_yours"})
    mobile = next(e for e in hass.config_entries.async_entries(DOMAIN) if e.title == "Pocket")
    await give(hass, mobile, [bell])
    _, body = await phone.order(order="run", action=bell)
    assert body == {
        "result": "sent",
        "button": {"id": bell, "name": "Bell", "icon": "mdi:gate", "biometric": False},
    }


async def test_a_removed_phone_is_out(hass, house, phone) -> None:
    mobile = next(e for e in hass.config_entries.async_entries(DOMAIN) if e.title == "Pocket")
    await hass.config_entries.async_remove(mobile.entry_id)
    assert await phone.order(order="config") == (401, {"refused": "not_signed"})


async def test_the_code_works_once_and_only_for_a_phone(hass, house, hass_client_no_auth) -> None:
    client = await hass_client_no_auth()
    result = await start_mobile(hass)
    code = result["description_placeholders"]["code"]
    data = result["data_schema"].schema["qr"].config["data"]
    assert data == f"marc2d://join?url=https%3A%2F%2Fhome.example.com&code={code}"

    waiting = await hass.config_entries.flow.async_configure(result["flow_id"], {})
    assert waiting["errors"] == {"base": "not_scanned"}
    phone = Phone(client)
    assert await phone.join(code) == 200
    assert await phone.join(code) == 401
    # Until the form is sent it has no place: nothing it signs is obeyed.
    assert (await phone.order(order="config"))[0] == 401

    other = (await start_mobile(hass, "Other"))["description_placeholders"]["code"]
    assert (await client.post("/api/marc2d/enroll", json={"code": other})).status == 401


async def test_wrong_codes_close_the_open_ones(hass, house, hass_client_no_auth) -> None:
    phone = Phone(await hass_client_no_auth())
    code = (await start_mobile(hass))["description_placeholders"]["code"]
    for _ in range(MAX_FAILURES):
        assert await phone.join("WRONG") == 401
    assert await phone.join(code) == 401


async def test_an_app_without_buttons_is_not_asked_about_them(
    hass, house, hass_client_no_auth
) -> None:
    phone = Phone(await hass_client_no_auth())
    phone.components = [1]
    code = (await start_mobile(hass, "Odd"))["description_placeholders"]["code"]
    assert await phone.join(code) == 400
    phone.components = []
    result = await start_mobile(hass)
    await phone.join(result["description_placeholders"]["code"])
    created = await hass.config_entries.flow.async_configure(result["flow_id"], {})
    options = await hass.config_entries.options.async_init(created["result"].entry_id)
    assert options["reason"] == "no_components"


async def test_the_two_keys_must_be_different(hass, house, hass_client_no_auth) -> None:
    phone = Phone(await hass_client_no_auth())
    phone.keys["biometric"] = phone.keys["device"]
    code = (await start_mobile(hass))["description_placeholders"]["code"]
    assert await phone.join(code) == 400


@pytest.mark.parametrize(
    "body",
    [
        b"not json",
        b"[]",
        b"{}",
        b"x" * 5000,
        json.dumps({"payload": "!", "signature": ""}).encode(),
        json.dumps({"payload": "ñ", "signature": ""}).encode(),
        json.dumps({"payload": base64.b64encode(b"[]").decode(), "signature": ""}).encode(),
        json.dumps({"payload": base64.b64encode(b"nope").decode(), "signature": ""}).encode(),
        b"[" * 4000,
        json.dumps({"payload": base64.b64encode(b"[" * 2900).decode(), "signature": ""}).encode(),
    ],
)
async def test_malformed_orders(hass, house, phone, body) -> None:
    for url in (URL, ENROLL_URL):
        assert (await phone.client.post(url, data=body)).status == 400


async def test_malformed_signed_orders(hass, house, phone) -> None:
    assert (await phone.order(order="run", action=["x"]))[1] == {"refused": "not_yours"}
    assert (await phone.order(order="dance"))[1] == {"refused": "unknown_order"}
    assert (await phone.send(phone.sign({"key": "device"})))[1] == {"refused": "malformed"}
    odd = phone.sign({"key": "device", "challenge": "\ud800"})
    assert (await phone.send(odd))[1] == {"refused": "malformed"}


async def test_only_an_encrypted_address_from_outside(hass, house) -> None:
    hass.config.external_url = "http://home.example.com"
    assert (await start_mobile(hass))["reason"] == "no_external_url"


async def test_the_house_is_one_and_has_no_options(hass, house) -> None:
    menu = await hass.config_entries.flow.async_init(DOMAIN, context={"source": SOURCE_USER})
    assert "house" not in menu["menu_options"]
    assert not house.supports_options
    result = await hass.config_entries.flow.async_init(
        DOMAIN, context={"source": SOURCE_RECONFIGURE, "entry_id": house.entry_id}
    )
    assert result["reason"] == "only_panels"


async def test_a_phone_has_nothing_to_choose_without_actions(
    hass, house, hass_client_no_auth
) -> None:
    phone = Phone(await hass_client_no_auth())
    result = await start_mobile(hass)
    await phone.join(result["description_placeholders"]["code"])
    created = await hass.config_entries.flow.async_configure(result["flow_id"], {})
    options = await hass.config_entries.options.async_init(created["result"].entry_id)
    assert options["reason"] == "no_actions"


@pytest.mark.parametrize(
    ("changes", "field", "error"),
    [
        ({"confirm_state": None}, "confirm_state", "confirm_incomplete"),
        ({"sequence": []}, "sequence", "invalid_sequence"),
        ({"sequence": [{"nope": 1}]}, "sequence", "invalid_sequence"),
    ],
)
async def test_an_action_that_makes_no_sense(hass, house, changes, field, error) -> None:
    result = await add_action(hass, house, **changes)
    assert result["type"] is FlowResultType.FORM
    assert result["errors"] == {field: error}


async def test_an_action_is_changed_keeping_its_place_on_the_phones(hass, house, phone) -> None:
    action = only_action(house)
    result = await hass.config_entries.subentries.async_init(
        (house.entry_id, "action"),
        context={"source": SOURCE_RECONFIGURE, "subentry_id": action},
    )
    result = await hass.config_entries.subentries.async_configure(
        result["flow_id"], GATE | {"name": "Big gate"}
    )
    assert result["reason"] == "reconfigure_successful"
    _, body = await phone.order(order="config")
    assert [(b["id"], b["name"]) for b in body["buttons"]] == [(action, "Big gate")]


async def test_an_order_that_arrives_in_pieces(hass, house, phone) -> None:
    envelope = phone.sign(
        {"challenge": await phone.challenge(), "key": "device", "order": "config"}
    )
    raw = json.dumps(envelope).encode()

    async def pieces():
        yield raw[:50]
        await asyncio.sleep(0.05)
        yield raw[50:]

    assert (await phone.client.post(URL, data=pieces())).status == 200


async def test_two_presses_while_the_gate_opens_are_one_pulse(hass, house, phone) -> None:
    calls = gate(hass, opens=False)
    order = {"order": "run", "action": only_action(house)}
    presses = asyncio.gather(phone.order("biometric", **order), phone.order("biometric", **order))
    await asyncio.sleep(0.2)
    hass.states.async_set(SENSOR, "on")
    assert [body["result"] for _, body in await presses] == ["done", "done"]
    assert len(calls) == 1


async def test_every_press_counts_if_it_must_not_be_skipped(hass, house, phone) -> None:
    calls = gate(hass, opens=False)
    await add_action(hass, house, name="Pulse", skip_if_done=False)
    pulse = [*house.subentries][1]
    mobile = next(e for e in hass.config_entries.async_entries(DOMAIN) if e.title == "Pocket")
    await give(hass, mobile, [pulse])
    order = {"order": "run", "action": pulse}
    await asyncio.gather(phone.order("biometric", **order), phone.order("biometric", **order))
    assert len(calls) == 2


async def test_the_answer_does_not_wait_for_what_follows_the_door(hass, house, phone) -> None:
    gate(hass)
    await add_action(hass, house, name="Slow", sequence=[*GATE["sequence"], {"delay": 30}])
    slow = [*house.subentries][1]
    mobile = next(e for e in hass.config_entries.async_entries(DOMAIN) if e.title == "Pocket")
    await give(hass, mobile, [slow])
    async with asyncio.timeout(5):
        _, body = await phone.order("biometric", order="run", action=slow)
    assert body["result"] == "done"


@pytest.mark.parametrize("error", [TimeoutError, RuntimeError])
async def test_a_device_that_breaks_fails(hass, house, phone, error) -> None:
    hass.states.async_set(SENSOR, "off")

    async def broken(_) -> None:
        raise error("no answer")

    hass.services.async_register("switch", "turn_on", broken)
    status, body = await phone.order("biometric", order="run", action=only_action(house))
    assert (status, body["result"]) == (200, "failed")


async def test_an_action_leaves_nothing_behind(hass, house, phone) -> None:
    gate(hass)
    before = len(hass.data.get(DATA_SCRIPTS, {}))
    await phone.order("biometric", order="run", action=only_action(house))
    await hass.async_block_till_done()
    assert len(hass.data[DATA_SCRIPTS]) == before


async def test_a_disabled_house_runs_nothing(hass, house, phone) -> None:
    calls = gate(hass)
    action = only_action(house)
    await hass.config_entries.async_set_disabled_by(house.entry_id, ConfigEntryDisabler.USER)
    assert (await phone.order(order="config"))[1]["buttons"] == []
    _, body = await phone.order("biometric", order="run", action=action)
    assert body == {"refused": "not_yours"}
    assert not calls


async def test_a_panel_may_have_any_name(hass, enable_custom_integrations, hass_owner_user) -> None:
    hass.config.internal_url = "http://192.0.2.1:8123"
    assert await async_setup_component(hass, "http", {})
    panel = await choose(hass, "panel")
    await hass.config_entries.flow.async_configure(panel["flow_id"], {"panel": "House"})
    assert (await choose(hass, "house"))["type"] is FlowResultType.CREATE_ENTRY


async def test_a_stopped_script_still_gets_an_answer(hass, house, phone) -> None:
    calls = gate(hass, opens=False)

    async def stopped(_) -> None:
        calls.append(_)
        raise asyncio.CancelledError

    hass.services.async_register("switch", "turn_on", stopped)
    status, body = await phone.order("biometric", order="run", action=only_action(house))
    assert (status, body["result"]) == (200, "unconfirmed")


@pytest.mark.parametrize("lost", ["unavailable", "unknown", None])
async def test_a_sensor_that_comes_back_confirms_nothing(hass, house, phone, lost) -> None:
    gate(hass, opens=False)
    if lost is None:
        hass.states.async_remove(SENSOR)
    else:
        hass.states.async_set(SENSOR, lost)
    press = hass.async_create_task(phone.order("biometric", order="run", action=only_action(house)))
    await asyncio.sleep(0.2)
    hass.states.async_set(SENSOR, "on")
    assert (await press)[1]["result"] == "unconfirmed"
