"""Add a panel or a phone, showing the QR code it scans, or the actions of the house."""

from __future__ import annotations

from typing import Any
from urllib.parse import urlencode

import probatio

from homeassistant.config_entries import (
    ConfigEntry,
    ConfigFlow,
    ConfigFlowResult,
    ConfigSubentryFlow,
    OptionsFlow,
)
from homeassistant.core import callback
from homeassistant.helpers.network import NoURLAvailableError, get_url
from homeassistant.helpers.selector import (
    QrCodeSelector,
    QrCodeSelectorConfig,
    QrErrorCorrectionLevel,
)
from homeassistant.util import slugify

from .enrollment import DOMAIN, Enrollment, async_remove_user, get_registry
from .house import (
    CONF_KIND,
    KIND_HOUSE,
    KIND_MOBILE,
    SUBENTRY_ACTION,
    ActionFlow,
    is_panel,
)
from .mobile import CONF_COMPONENTS, CONF_KEYS, CONF_MOBILE_ID, MobileOptionsFlow
from .options_flow import Marc2dOptionsFlow
from .websocket import CONF_USER_ID

CONF_PANEL = "panel"
CONF_MOBILE = "mobile"
MENU = {"panel": "A panel", "mobile": "A phone"}
MENU_HOUSE = {"house": "The house's actions, for the phones"}


class Marc2dConfigFlow(ConfigFlow, domain=DOMAIN):
    """The entry is created after the panel gets its token, not before."""

    VERSION = 1

    def __init__(self) -> None:
        self._panel = ""
        self._url = ""
        self._enrollment: Enrollment | None = None
        self._finished = False
        self._rejoining: ConfigEntry | None = None

    @staticmethod
    @callback
    def async_get_options_flow(config_entry: ConfigEntry) -> OptionsFlow:
        return Marc2dOptionsFlow() if is_panel(config_entry) else MobileOptionsFlow()

    @classmethod
    @callback
    def async_supports_options_flow(cls, config_entry: ConfigEntry) -> bool:
        return config_entry.data.get(CONF_KIND) != KIND_HOUSE

    @classmethod
    @callback
    def async_get_supported_subentry_types(
        cls, config_entry: ConfigEntry
    ) -> dict[str, type[ConfigSubentryFlow]]:
        house = config_entry.data.get(CONF_KIND) == KIND_HOUSE
        return {SUBENTRY_ACTION: ActionFlow} if house else {}

    async def async_step_user(self, user_input: dict[str, Any] | None = None) -> ConfigFlowResult:
        entries = self._async_current_entries()
        has_house = any(entry.data.get(CONF_KIND) == KIND_HOUSE for entry in entries)
        menu = MENU if has_house else MENU | MENU_HOUSE
        return self.async_show_menu(step_id="user", menu_options=menu)

    async def async_step_house(self, user_input: dict[str, Any] | None = None) -> ConfigFlowResult:
        # With a colon, which no panel's has: a panel may well be called "House".
        await self.async_set_unique_id(f"{CONF_KIND}:{KIND_HOUSE}")
        self._abort_if_unique_id_configured()
        name = self.hass.config.location_name
        return self.async_create_entry(title=name, data={CONF_KIND: KIND_HOUSE})

    async def async_step_mobile(self, user_input: dict[str, Any] | None = None) -> ConfigFlowResult:
        if user_input is None:
            return self.async_show_form(
                step_id="mobile",
                data_schema=probatio.Schema({probatio.Required(CONF_MOBILE): str}),
            )
        self._panel = user_input[CONF_MOBILE].strip()
        await self.async_set_unique_id(f"{KIND_MOBILE}:{slugify(self._panel)}")
        self._abort_if_unique_id_configured()
        try:
            # A phone leaves home: only an address that works, and is encrypted, everywhere.
            self._url = get_url(self.hass, allow_internal=False, allow_ip=False, require_ssl=True)
        except NoURLAvailableError:
            return self.async_abort(reason="no_external_url")
        return await self.async_step_scan_mobile()

    async def async_step_scan_mobile(
        self, user_input: dict[str, Any] | None = None
    ) -> ConfigFlowResult:
        """Show the code until the phone has left its keys."""
        registry = get_registry(self.hass)
        enrollment = self._enrollment
        if user_input is not None and enrollment and enrollment.keys:
            self._finished = True
            return self.async_create_entry(
                title=self._panel,
                data={
                    CONF_KIND: KIND_MOBILE,
                    CONF_MOBILE_ID: enrollment.mobile_id,
                    CONF_KEYS: enrollment.keys,
                    CONF_COMPONENTS: enrollment.components,
                },
            )
        if enrollment is None or not registry.is_open(enrollment):
            if enrollment is not None:
                registry.close(enrollment)
            enrollment = self._enrollment = registry.start_mobile(self._panel)
        payload = urlencode({"url": self._url, "code": enrollment.code})
        return self._show_qr(
            "scan_mobile",
            f"marc2d://join?{payload}",
            enrollment.code,
            {"base": "not_scanned"} if user_input is not None else {},
        )

    async def async_step_panel(self, user_input: dict[str, Any] | None = None) -> ConfigFlowResult:
        if user_input is None:
            return self.async_show_form(
                step_id="panel",
                data_schema=probatio.Schema({probatio.Required(CONF_PANEL): str}),
            )
        self._panel = user_input[CONF_PANEL].strip()
        await self.async_set_unique_id(slugify(self._panel))
        self._abort_if_unique_id_configured()
        return await self._show_code()

    async def async_step_reconfigure(
        self, user_input: dict[str, Any] | None = None
    ) -> ConfigFlowResult:
        """Join a panel again after reinstalling its app, keeping its options and entities."""
        self._rejoining = self._get_reconfigure_entry()
        if not is_panel(self._rejoining):
            return self.async_abort(reason="only_panels")
        self._panel = self._rejoining.data[CONF_PANEL]
        return await self._show_code()

    async def _show_code(self) -> ConfigFlowResult:
        try:
            # The panel lives in the home network: never send it to the external URL.
            self._url = get_url(self.hass, allow_external=False, allow_cloud=False)
        except NoURLAvailableError:
            return self.async_abort(reason="no_internal_url")
        return await self.async_step_scan()

    async def async_step_scan(self, user_input: dict[str, Any] | None = None) -> ConfigFlowResult:
        """Show the code until the panel has redeemed it."""
        registry = get_registry(self.hass)
        enrollment = self._enrollment
        if user_input is not None and enrollment and enrollment.user_id:
            self._finished = True
            if self._rejoining is not None:
                return self.async_abort(reason="rejoined")
            return self.async_create_entry(
                title=self._panel,
                data={CONF_PANEL: self._panel, CONF_USER_ID: enrollment.user_id},
            )
        errors = {"base": "not_scanned"} if user_input is not None else {}
        if enrollment is None or not registry.is_open(enrollment):
            if enrollment is not None:
                registry.close(enrollment)
            rejoining = self._rejoining.data[CONF_USER_ID] if self._rejoining else None
            enrollment = self._enrollment = registry.start(self._panel, rejoining)

        payload = urlencode({"url": self._url, "code": enrollment.code})
        return self._show_qr("scan", f"marc2d://enroll?{payload}", enrollment.code, errors)

    def _show_qr(self, step: str, data: str, code: str, errors: dict[str, str]) -> ConfigFlowResult:
        return self.async_show_form(
            step_id=step,
            data_schema=probatio.Schema(
                {
                    probatio.Optional("qr"): QrCodeSelector(
                        QrCodeSelectorConfig(
                            data=data,
                            scale=8,
                            error_correction_level=QrErrorCorrectionLevel.LOW,
                        )
                    )
                }
            ),
            description_placeholders={"url": self._url, "code": code},
            errors=errors,
        )

    def async_remove(self) -> None:
        """Clean up an abandoned flow, even if the panel already has its token."""
        enrollment = self._enrollment
        if enrollment is None or self._finished:
            return
        get_registry(self.hass).close(enrollment)
        # A panel joining again keeps its user: the app may already be using its new token.
        if enrollment.user_id and enrollment.rejoining is None:
            self.hass.async_create_task(async_remove_user(self.hass, enrollment.user_id))
