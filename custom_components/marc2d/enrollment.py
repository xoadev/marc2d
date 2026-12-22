"""One-time codes that a panel exchanges for its own access token, and a phone for its place."""

from __future__ import annotations

from dataclasses import dataclass, field
from datetime import timedelta
from http import HTTPStatus
import secrets
import time
from typing import Any
import uuid

from aiohttp import web

from homeassistant.auth.const import GROUP_ID_USER
from homeassistant.auth.models import TOKEN_TYPE_LONG_LIVED_ACCESS_TOKEN, User
from homeassistant.components.http import HomeAssistantView
from homeassistant.core import HomeAssistant, callback

DOMAIN = "marc2d"

CODE_LIFETIME = 600.0
# Short enough to type on the panel if its camera cannot read the QR code.
CODE_LENGTH = 8
# No 0/O or 1/I, which are confused when typing the code.
CODE_ALPHABET = "23456789ABCDEFGHJKLMNPQRSTUVWXYZ"
# The endpoint has no authentication: past this many failures, every open code dies.
MAX_FAILURES = 10
TOKEN_LIFETIME = timedelta(days=3650)


@dataclass
class Enrollment:
    """A panel being added or joining again: `user_id` is set once it has its token.

    `rejoining` is the user of a panel already added, which keeps it, with its options and entities.
    """

    panel: str
    code: str
    expires_at: float
    user_id: str | None = None
    rejoining: str | None = None
    # Only a phone's: its keys are set once it has used its code.
    mobile_id: str | None = None
    keys: dict[str, str] | None = None
    components: list[str] = field(default_factory=list)


class EnrollmentRegistry:
    """The open codes. They live in memory: a restart invalidates them, which is safe."""

    def __init__(self, hass: HomeAssistant) -> None:
        self._hass = hass
        self._open: dict[str, Enrollment] = {}
        self._failures = 0

    @callback
    def start(self, panel: str, rejoining: str | None = None) -> Enrollment:
        code = "".join(secrets.choice(CODE_ALPHABET) for _ in range(CODE_LENGTH))
        enrollment = Enrollment(panel, code, time.monotonic() + CODE_LIFETIME, rejoining=rejoining)
        self._open[code] = enrollment
        return enrollment

    @callback
    def start_mobile(self, name: str) -> Enrollment:
        enrollment = self.start(name)
        enrollment.mobile_id = uuid.uuid4().hex
        return enrollment

    @callback
    def redeem_mobile(
        self, code: Any, keys: dict[str, str], components: list[str]
    ) -> Enrollment | None:
        enrollment = self._take(code, mobile=True) if isinstance(code, str) else None
        if enrollment is not None:
            enrollment.keys = keys
            enrollment.components = components
        return enrollment

    @callback
    def is_open(self, enrollment: Enrollment) -> bool:
        return (
            self._open.get(enrollment.code) is enrollment
            and time.monotonic() < enrollment.expires_at
        )

    @callback
    def close(self, enrollment: Enrollment) -> None:
        if self._open.get(enrollment.code) is enrollment:
            del self._open[enrollment.code]

    def _take(self, code: str, mobile: bool) -> Enrollment | None:
        """Each code opens only its own door: a phone's never gives a Home Assistant token."""
        enrollment = self._open.pop(code.strip().upper(), None)
        if (
            enrollment is None
            or (enrollment.mobile_id is not None) != mobile
            or time.monotonic() >= enrollment.expires_at
        ):
            self._failures += 1
            if self._failures >= MAX_FAILURES:
                self._open.clear()
                self._failures = 0
            return None
        self._failures = 0
        return enrollment

    async def redeem(self, code: str) -> tuple[Enrollment, str] | None:
        # Taken out before any await: two simultaneous requests cannot both succeed.
        if (enrollment := self._take(code, mobile=False)) is None:
            return None

        auth = self._hass.auth
        user = await self._panel_user(enrollment)
        if user is None:
            return None
        refresh_token = await auth.async_create_refresh_token(
            user,
            client_name=DOMAIN,
            token_type=TOKEN_TYPE_LONG_LIVED_ACCESS_TOKEN,
            access_token_expiration=TOKEN_LIFETIME,
        )
        enrollment.user_id = user.id
        return enrollment, auth.async_create_access_token(refresh_token)

    async def _panel_user(self, enrollment: Enrollment) -> User | None:
        """The panel's own unprivileged user: removing the panel revokes just its access.

        A panel joining again keeps its user, and the tokens it had are revoked: whoever holds the
        old one, such as a phone reset or given away, is out.
        """
        auth = self._hass.auth
        if enrollment.rejoining is None:
            return await auth.async_create_user(
                f"marc2d {enrollment.panel}", group_ids=[GROUP_ID_USER], local_only=True
            )
        user = await auth.async_get_user(enrollment.rejoining)
        if user is not None:
            for token in list(user.refresh_tokens.values()):
                auth.async_remove_refresh_token(token)
        return user


class EnrollView(HomeAssistantView):
    """Where the panel, which has no credentials yet, redeems its code."""

    url = "/api/marc2d/enroll"
    name = "api:marc2d:enroll"
    requires_auth = False

    def __init__(self, registry: EnrollmentRegistry) -> None:
        self._registry = registry

    async def post(self, request: web.Request) -> web.Response:
        try:
            body: Any = await request.json()
        except ValueError:
            return self.json_message("Invalid JSON", HTTPStatus.BAD_REQUEST)
        code = body.get("code") if isinstance(body, dict) else None
        if not isinstance(code, str):
            return self.json_message("Missing code", HTTPStatus.BAD_REQUEST)

        redeemed = await self._registry.redeem(code)
        if redeemed is None:
            return self.json_message("Invalid code", HTTPStatus.UNAUTHORIZED)
        enrollment, token = redeemed
        return self.json({"token": token, "panel": enrollment.panel})


@callback
def get_registry(hass: HomeAssistant) -> EnrollmentRegistry:
    """Create the registry and its endpoint the first time a panel is added."""
    registry: EnrollmentRegistry | None = hass.data.get(DOMAIN)
    if registry is None:
        registry = hass.data[DOMAIN] = EnrollmentRegistry(hass)
        hass.http.register_view(EnrollView(registry))
    return registry


async def async_remove_user(hass: HomeAssistant, user_id: str) -> None:
    """Remove a panel's user, which revokes its token and closes its connections."""
    if (user := await hass.auth.async_get_user(user_id)) is not None:
        await hass.auth.async_remove_user(user)
