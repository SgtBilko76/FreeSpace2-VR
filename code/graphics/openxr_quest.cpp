#include "openxr_quest.h"

const char* const OPENXR_QUEST_PAD_NAME = "Quest Touch (VR)";

#if defined(FS_OPENXR) && defined(__ANDROID__)

#include <jni.h>
#include <android/log.h>
#include <sys/system_properties.h>
#include <SDL3/SDL.h>

#define XR_USE_PLATFORM_ANDROID
#include "openxr_internal.h"

// OpenXR structs are initialised with their type only; the rest is zeroed on purpose
#pragma clang diagnostic ignored "-Wmissing-field-initializers"

#include "graphics/2d.h"
#include "graphics/render.h"
#include "graphics/openxr_quest_keyboard.h"
#include "graphics/openxr_quest_radial.h"
#include "graphics/openxr_quest_setup.h"
#include "osapi/osregistry.h"
#include "controlconfig/controlsconfig.h"
#include "io/key.h"
#include "io/mouse.h"
#include "osapi/osapi.h"
#include "playerman/player.h"
#include "hud/hudsquadmsg.h"
#include "gamesnd/gamesnd.h"
#include "popup/popupdead.h"

#define QLOG(...) __android_log_print(ANDROID_LOG_INFO, "QuestVR", __VA_ARGS__)

namespace {

enum Hand { LEFT = 0, RIGHT = 1 };

XrActionSet actionSet = XR_NULL_HANDLE;
XrAction aimPose = XR_NULL_HANDLE;
XrAction trigger = XR_NULL_HANDLE;
XrAction grip = XR_NULL_HANDLE;
XrAction stick = XR_NULL_HANDLE;
XrAction stickClick = XR_NULL_HANDLE;
XrAction btnA = XR_NULL_HANDLE, btnB = XR_NULL_HANDLE, btnX = XR_NULL_HANDLE, btnY = XR_NULL_HANDLE;
XrAction btnMenu = XR_NULL_HANDLE;
XrPath handPath[2] = { XR_NULL_PATH, XR_NULL_PATH };
XrSpace aimSpace[2] = { XR_NULL_HANDLE, XR_NULL_HANDLE };
bool actionsReady = false;

SDL_Joystick* pad = nullptr;

// previous button states for edge detection
bool prevTrigger = false;
bool prevA = false, prevB = false, prevX = false, prevY = false, prevMenu = false;
int pointerHand = RIGHT;

// keys injected this frame that must be released on the next update
SCP_vector<int> pendingKeyUps;

// Throttle lever (0 = stop .. 1 = full), driven by the left stick Y and held where it is left.
// Afterburner detent: with the lever already at full, pushing the left stick forward again (after
// letting it back) holds the afterburner.
float throttleLever = 0.0f;
bool boostArmed = false; // lever was at full when the stick came back: the next full push boosts
// Radial menus in flight. Left grip held: flight functions, picked with the left stick, released
// to trigger (stick centred = nothing); clockwise from the top. An item sends a pad button
// (bound in control_config_quest_touch_defaults) and/or up to two key presses (default keys).
// Right grip held: the comms ring (see commsRingBuild).
struct RadialItem {
	const char* label;
	int button; // SDL_GamepadButton or -1
	int key, key2; // key codes or 0
};
const RadialItem RADIAL_LEFT[] = {
	{ "Shields\nfront", SDL_GAMEPAD_BUTTON_START, 0, 0 },
	{ "Next\ntarget", SDL_GAMEPAD_BUTTON_MISC1, 0, 0 },
	{ "Target\nattacker", SDL_GAMEPAD_BUTTON_RIGHT_PADDLE1, 0, 0 },
	{ "Next\nsubsystem", SDL_GAMEPAD_BUTTON_LEFT_PADDLE1, 0, 0 },
	{ "Counter-\nmeasure", SDL_GAMEPAD_BUTTON_LEFT_SHOULDER, 0, 0 },
	{ "Nearest\nfriendly", -1, KEY_F, 0 },
	{ "Escort\nship", -1, KEY_E, 0 },
	{ "Bomb /\nbomber", -1, KEY_B, 0 },
	{ "Shields\nrear", SDL_GAMEPAD_BUTTON_BACK, 0, 0 },
	{ "Chase\nview", SDL_GAMEPAD_BUTTON_MISC2, 0, 0 },
	{ "Comms\nmenu", SDL_GAMEPAD_BUTTON_RIGHT_PADDLE2, 0, 0 },
	{ "Warp\nout", SDL_GAMEPAD_BUTTON_MISC3, 0, 0 },
	{ "Balance\npower", SDL_GAMEPAD_BUTTON_TOUCHPAD, 0, 0 },
	{ "Power to\nengines", SDL_GAMEPAD_BUTTON_MISC6, 0, 0 },
	{ "Power to\nshields", SDL_GAMEPAD_BUTTON_MISC5, 0, 0 },
	{ "Power to\nweapons", SDL_GAMEPAD_BUTTON_MISC4, 0, 0 },
};
struct Ring {
	const RadialItem* items;
	int count;
	bool open = false;      // shown (grip held long enough)
	bool prevOpen = false;
	int sel = -1;           // highlighted item, -1 = none (stick centred)
	int pulseItem = -1, pulse = 0; // item whose pad button is held down for a few frames
	int drawnSel = -2;      // selection in the last uploaded image (-2 = none yet)
	int gen = 0, drawnGen = -1; // contents version (the right ring is rebuilt from the comms menu)
	const int* dim = nullptr;    // per item: greyed out
};
Ring rings[2] = { { RADIAL_LEFT, static_cast<int>(sizeof(RADIAL_LEFT) / sizeof(RADIAL_LEFT[0])) }, { nullptr, 0 } };
constexpr float RIGHT_RING_DELAY = 0.35f; // right grip held this long opens the comms ring
float gripRDownSince = -1.0f;

void pressKey(int key);
void commsRingReset();

// stick direction -> ring item (keeps the last one while the stick is between centre and the rim)
void ringSelect(Ring& r, const XrVector2f& st)
{
	if (r.count <= 0) {
		r.sel = -1;
		return;
	}
	const float mag = std::sqrt(st.x * st.x + st.y * st.y);
	if (mag > 0.5f) {
		float ang = std::atan2(st.x, st.y); // clockwise from straight up
		if (ang < 0.0f)
			ang += 2.0f * PI;
		r.sel = static_cast<int>(std::lround(ang / (2.0f * PI / r.count))) % r.count;
	} else if (mag < 0.3f) {
		r.sel = -1;
	}
}

// ring closed: fire its highlighted item
void ringRelease(Ring& r)
{
	if (r.prevOpen && !r.open && r.sel >= 0) {
		const RadialItem& it = r.items[r.sel];
		if (it.button >= 0) {
			r.pulseItem = r.sel;
			r.pulse = 2;
		}
		if (it.key)
			pressKey(it.key);
		if (it.key2)
			pressKey(it.key2);
	}
	if (!r.open)
		r.sel = -1;
	r.prevOpen = r.open;
}

void ringsReset()
{
	for (auto& r : rings) {
		r.open = r.prevOpen = false;
		r.sel = r.pulseItem = -1;
		r.pulse = 0;
		r.drawnSel = -2;
	}
	gripRDownSince = -1.0f;
	commsRingReset();
}

// Right grip ring = the comms menu, one level per grip press: hold the right grip (the comms
// menu opens), point the right stick, release. The next level (ship / wing list, orders) is then
// shown above the hand until the next press; releasing with the stick centred closes the menu.
// Items are picked with Hud_set_lua_key (MsgItems index), so it works whatever page the HUD
// gauge shows. A short tap of the right grip does nothing (the afterburner is the throttle push).
constexpr int RING_MAX = 16;
constexpr int RI_MORE = -3;
bool rightPreview = false;     // comms level shown above the hand while the grip is up
int commsOffset = 0;           // first MsgItems entry shown when a level has more than fits
SCP_string rightLabels[RING_MAX];
RadialItem rightItems[RING_MAX];
int rightIndex[RING_MAX];  // MsgItems index or RI_MORE
int rightDim[RING_MAX];
SCP_string rightSig;           // contents of the built ring

void commsRingReset()
{
	rightPreview = false;
	commsOffset = 0;
}

// "Destroy my target" -> "Destroy my\ntarget" (two lines for long entries)
SCP_string ringLabel(const SCP_string& in)
{
	SCP_string s = in;
	if (s.size() > 22)
		s = s.substr(0, 21) + ".";
	if (s.size() <= 11)
		return s;
	size_t best = SCP_string::npos;
	for (size_t i = 0; i < s.size(); i++)
		if (s[i] == ' ' && (best == SCP_string::npos || std::abs((int)i - (int)s.size() / 2) < std::abs((int)best - (int)s.size() / 2)))
			best = i;
	if (best != SCP_string::npos)
		s[best] = '\n';
	return s;
}

// fills rings[RIGHT] from the comms menu; comms = the game's comms menu is open
void commsRingBuild(bool comms)
{
	int n = 0;
	SCP_string sig;
	auto add = [&n, &sig](const SCP_string& label, int index, int dimmed) {
		rightLabels[n] = ringLabel(label);
		rightIndex[n] = index;
		rightDim[n] = dimmed;
		rightItems[n] = RadialItem{ rightLabels[n].c_str(), -1, 0, 0 };
		sig += label + (dimmed ? "~|" : "|");
		n++;
	};
	if (comms && hud_squadmsg_items_ready()) {
		SCP_vector<int> vis;
		for (int i = 0; i < static_cast<int>(MsgItems.size()); i++)
			if (MsgItems[i].active >= 0)
				vis.push_back(i);
		const int room = RING_MAX;
		const bool more = static_cast<int>(vis.size()) > room;
		const int shown = more ? room - 1 : static_cast<int>(vis.size());
		if (!more || commsOffset >= static_cast<int>(vis.size()))
			commsOffset = 0;
		for (int j = 0; j < shown && commsOffset + j < static_cast<int>(vis.size()); j++) {
			const int i = vis[commsOffset + j];
			add(MsgItems[i].text, i, MsgItems[i].active == 0);
		}
		if (more)
			add("More...", RI_MORE, 0);
		sig = SCP_string(Squad_msg_title) + "#" + sig;
	}
	Ring& r = rings[RIGHT];
	r.items = rightItems;
	r.count = n;
	r.dim = rightDim;
	if (sig != rightSig) {
		rightSig = sig;
		r.gen++;
		if (r.sel >= n)
			r.sel = -1;
		if (n > 0)
			QLOG("right ring: %s", sig.c_str());
	}
}

// right grip released with the ring open: run the highlighted entry
void commsRingRelease(bool comms)
{
	Ring& r = rings[RIGHT];
	if (r.prevOpen && !r.open) {
		if (r.sel < 0 || r.sel >= r.count) {
			if (comms)
				hud_squadmsg_toggle();
			QLOG("right ring: closed");
		} else {
			const int idx = rightIndex[r.sel];
			if (idx == RI_MORE) {
				commsOffset += r.count - 1;
			} else if (comms && idx >= 0 && idx < static_cast<int>(MsgItems.size()) && MsgItems[idx].active > 0) {
				QLOG("right ring: picked '%s' (%s)", MsgItems[idx].text.c_str(), Squad_msg_title);
				Hud_set_lua_key(idx);
				commsOffset = 0;
			} else {
				gamesnd_play_iface(InterfaceSounds::GENERAL_FAIL);
			}
		}
	}
	if (!r.open)
		r.sel = -1;
	r.prevOpen = r.open;
}
bool prevCommsUp = false, prevCommsDown = false;
float lastUpdateSeconds = -1.0f;
// left stick click: tap = autopilot (sent on release), hold = warp out
constexpr float WARP_HOLD_SECONDS = 1.0f;
float clickLDownSince = -1.0f;   // < 0: not held
bool clickLWarpSent = false;
int autopilotPulse = 0, warpPulse = 0; // frames left to hold the pad button down

// Virtual keyboard (shown below the menu screen while a text field has focus)
static_assert(OPENXR_QUEST_KB_W == VR_KB_WIDTH_PX && OPENXR_QUEST_KB_H == VR_KB_HEIGHT_PX, "keyboard image size");
Uint64 textFieldMs = 0;       // last frame a focused text input box was processed
bool kbVisible = false;
bool kbDirty = true;          // image must be redrawn
VrKeyboard kb;
XrVector3f kbPos{ 0.0f, 0.0f, 0.0f };
XrQuaternionf kbQuat{ 0.0f, 0.0f, 0.0f, 1.0f };
float kbW = 1.1f, kbH = 1.1f * VR_KB_HEIGHT_PX / VR_KB_WIDTH_PX;
bool kbTrig[2] = { false, false };    // trigger state per hand (with hysteresis)
bool kbHeld[2] = { false, false };    // this trigger press started on the keyboard
Uint64 kbRepeatMs = 0;                // next Backspace repeat

// Stick layout, picked on the controller setup panel (long press of the left Menu button in
// flight) and saved in the config:
// VR_STICKS_JET (right stick flies, left stick = throttle lever + roll) or VR_STICKS_CLASSIC.
// The panel shares the keyboard's quad (never both: the keyboard wins).
int stickLayout = -1;                 // -1 = not read yet
bool suVisible = false, suDirty = true;
bool suTrig[2] = { false, false };
int suHover[2] = { VR_SETUP_NONE, VR_SETUP_NONE };
const char* const STICK_CONFIG_SECTION = "QuestVR";
const char* const STICK_CONFIG_KEY = "StickLayout";

XrPath path(const char* s)
{
	XrPath p = XR_NULL_PATH;
	xrStringToPath(xr_instance, s, &p);
	return p;
}

XrAction makeAction(const char* name, const char* localized, XrActionType type, bool perHand)
{
	XrActionCreateInfo info{ XR_TYPE_ACTION_CREATE_INFO };
	strncpy(info.actionName, name, XR_MAX_ACTION_NAME_SIZE - 1);
	strncpy(info.localizedActionName, localized, XR_MAX_LOCALIZED_ACTION_NAME_SIZE - 1);
	info.actionType = type;
	if (perHand) {
		info.countSubactionPaths = 2;
		info.subactionPaths = handPath;
	}
	XrAction a = XR_NULL_HANDLE;
	XrResult r = xrCreateAction(actionSet, &info, &a);
	if (r != XR_SUCCESS)
		QLOG("xrCreateAction(%s) failed: %d", name, (int)r);
	return a;
}

float getFloat(XrAction a, int hand)
{
	XrActionStateGetInfo gi{ XR_TYPE_ACTION_STATE_GET_INFO, nullptr, a, handPath[hand] };
	XrActionStateFloat st{ XR_TYPE_ACTION_STATE_FLOAT };
	if (xrGetActionStateFloat(xr_session, &gi, &st) != XR_SUCCESS || !st.isActive)
		return 0.0f;
	return st.currentState;
}

bool getBool(XrAction a, XrPath sub = XR_NULL_PATH)
{
	XrActionStateGetInfo gi{ XR_TYPE_ACTION_STATE_GET_INFO, nullptr, a, sub };
	XrActionStateBoolean st{ XR_TYPE_ACTION_STATE_BOOLEAN };
	if (xrGetActionStateBoolean(xr_session, &gi, &st) != XR_SUCCESS || !st.isActive)
		return false;
	return st.currentState == XR_TRUE;
}

XrVector2f getVec2(XrAction a, int hand)
{
	XrActionStateGetInfo gi{ XR_TYPE_ACTION_STATE_GET_INFO, nullptr, a, handPath[hand] };
	XrActionStateVector2f st{ XR_TYPE_ACTION_STATE_VECTOR2F };
	if (xrGetActionStateVector2f(xr_session, &gi, &st) != XR_SUCCESS || !st.isActive)
		return XrVector2f{ 0.0f, 0.0f };
	return st.currentState;
}

Sint16 axisValue(float v)
{
	v = std::max(-1.0f, std::min(1.0f, v));
	return static_cast<Sint16>(v * 32767.0f);
}

Sint16 triggerValue(float v)
{
	// SDL gamepad triggers: 0 (released) .. 32767 (full)
	v = std::max(0.0f, std::min(1.0f, v));
	return static_cast<Sint16>(v * 32767.0f);
}

void pressKey(int key)
{
	key_mark(key, 1, 0);
	pendingKeyUps.push_back(key);
}

void createPad()
{
	if (!SDL_InitSubSystem(SDL_INIT_JOYSTICK | SDL_INIT_GAMEPAD)) {
		QLOG("SDL joystick init failed: %s", SDL_GetError());
		return;
	}

	SDL_VirtualJoystickDesc desc;
	SDL_INIT_INTERFACE(&desc);
	desc.type = SDL_JOYSTICK_TYPE_GAMEPAD;
	desc.vendor_id = 0x2833;  // Oculus
	desc.product_id = 0x5157; // "WQ"
	desc.naxes = SDL_GAMEPAD_AXIS_COUNT;
	desc.nbuttons = SDL_GAMEPAD_BUTTON_COUNT;
	// consecutive masks: joystick axis/button index == SDL gamepad enum
	desc.axis_mask = (1u << SDL_GAMEPAD_AXIS_COUNT) - 1;
	desc.button_mask = (1u << SDL_GAMEPAD_BUTTON_COUNT) - 1;
	desc.name = OPENXR_QUEST_PAD_NAME;

	SDL_JoystickID id = SDL_AttachVirtualJoystick(&desc);
	if (id == 0) {
		QLOG("SDL_AttachVirtualJoystick failed: %s", SDL_GetError());
		return;
	}
	pad = SDL_OpenJoystick(id);
	QLOG("virtual gamepad '%s' attached (id %u, open %s)", OPENXR_QUEST_PAD_NAME, (unsigned)id, pad ? "ok" : SDL_GetError());

	// rest position: triggers released
	if (pad) {
		SDL_SetJoystickVirtualAxis(pad, SDL_GAMEPAD_AXIS_LEFT_TRIGGER, 0);
		SDL_SetJoystickVirtualAxis(pad, SDL_GAMEPAD_AXIS_RIGHT_TRIGGER, 0);
	}
}

void setPadNeutral()
{
	if (!pad)
		return;
	for (int a = 0; a < SDL_GAMEPAD_AXIS_COUNT; a++)
		SDL_SetJoystickVirtualAxis(pad, a, 0);
	// keep the throttle lever where it is (a centred axis would mean half speed)
	SDL_SetJoystickVirtualAxis(pad, SDL_GAMEPAD_AXIS_RIGHTY, axisValue(1.0f - 2.0f * throttleLever));
	for (int b = 0; b < SDL_GAMEPAD_BUTTON_COUNT; b++)
		SDL_SetJoystickVirtualButton(pad, b, false);
}

// Rotate v by unit quaternion q
XrVector3f rotate(const XrQuaternionf& q, const XrVector3f& v)
{
	// t = 2 * cross(q.xyz, v); v' = v + w*t + cross(q.xyz, t)
	XrVector3f t{ 2.0f * (q.y * v.z - q.z * v.y), 2.0f * (q.z * v.x - q.x * v.z), 2.0f * (q.x * v.y - q.y * v.x) };
	return XrVector3f{ v.x + q.w * t.x + (q.y * t.z - q.z * t.y),
		v.y + q.w * t.y + (q.z * t.x - q.x * t.z),
		v.z + q.w * t.z + (q.x * t.y - q.y * t.x) };
}

// Laser pointer: intersect the aim ray with the virtual screen drawn by
// gr_opengl_openxr_flip() (plane z = 4, height 4, width 4 * clip_aspect, centred on the
// recentre point xr_offset; FSO axes = OpenXR axes with z flipped).
bool pointerHit(int hand, float& mx, float& my)
{
	if (aimSpace[hand] == XR_NULL_HANDLE)
		return false;
	XrSpaceLocation loc{ XR_TYPE_SPACE_LOCATION };
	if (xrLocateSpace(aimSpace[hand], xr_space, xr_state.predictedDisplayTime, &loc) != XR_SUCCESS)
		return false;
	const XrSpaceLocationFlags need = XR_SPACE_LOCATION_POSITION_VALID_BIT | XR_SPACE_LOCATION_ORIENTATION_VALID_BIT;
	if ((loc.locationFlags & need) != need)
		return false;

	XrVector3f d = rotate(loc.pose.orientation, XrVector3f{ 0.0f, 0.0f, -1.0f });
	float px = loc.pose.position.x - xr_offset.xyz.x;
	float py = loc.pose.position.y - xr_offset.xyz.y;
	float pz = -loc.pose.position.z - xr_offset.xyz.z;
	float dx = d.x, dy = d.y, dz = -d.z;
	if (dz < 0.05f)
		return false;

	const float planeZ = 4.0f;
	float t = (planeZ - pz) / dz;
	float hx = px + t * dx;
	float hy = py + t * dy;

	float aspect = gr_screen.clip_aspect;
	float u = (hx / (2.0f * aspect) + 1.0f) * 0.5f;
	float v = (1.0f - hy / 2.0f) * 0.5f;
	if (u < -0.1f || u > 1.1f || v < -0.1f || v > 1.1f)
		return false;

	mx = std::max(0.0f, std::min(1.0f, u)) * (gr_screen.max_w - 1);
	my = std::max(0.0f, std::min(1.0f, v)) * (gr_screen.max_h - 1);
	return true;
}

// Same for the cockpit-fixed HUD layer (a 4:3 quad OPENXR_QUEST_HUD_DISTANCE ahead, centred on
// the recentred head); returns HUD canvas pixels (max_w x max_w / OPENXR_QUEST_HUD_ASPECT)
bool pointerHitHud(int hand, float& mx, float& my)
{
	if (aimSpace[hand] == XR_NULL_HANDLE)
		return false;
	XrSpaceLocation loc{ XR_TYPE_SPACE_LOCATION };
	if (xrLocateSpace(aimSpace[hand], xr_space, xr_state.predictedDisplayTime, &loc) != XR_SUCCESS)
		return false;
	const XrSpaceLocationFlags need = XR_SPACE_LOCATION_POSITION_VALID_BIT | XR_SPACE_LOCATION_ORIENTATION_VALID_BIT;
	if ((loc.locationFlags & need) != need)
		return false;

	XrVector3f d = rotate(loc.pose.orientation, XrVector3f{ 0.0f, 0.0f, -1.0f });
	const float px = loc.pose.position.x - xr_offset.xyz.x;
	const float py = loc.pose.position.y - xr_offset.xyz.y;
	const float pz = -loc.pose.position.z - xr_offset.xyz.z;
	const float dx = d.x, dy = d.y, dz = -d.z;
	if (dz < 0.05f)
		return false;

	const float D = OPENXR_QUEST_HUD_DISTANCE;
	const float t = (D - pz) / dz;
	const float hx = px + t * dx;
	const float hy = py + t * dy;

	const float tV = std::tan(openxr_quest_hud_half_fov());
	const float tH = tV * OPENXR_QUEST_HUD_ASPECT;
	if (tV <= 0.0f)
		return false;
	const float u = (hx / (D * tH) + 1.0f) * 0.5f;
	const float v = (1.0f - hy / (D * tV)) * 0.5f;
	if (u < -0.1f || u > 1.1f || v < -0.1f || v > 1.1f)
		return false;

	const float canvas_w = static_cast<float>(openxr_quest_hud_canvas_w());
	const float canvas_h = std::round(canvas_w / OPENXR_QUEST_HUD_ASPECT);
	mx = std::max(0.0f, std::min(1.0f, u)) * (canvas_w - 1);
	my = std::max(0.0f, std::min(1.0f, v)) * (canvas_h - 1);
	return true;
}

XrQuaternionf conjugate(const XrQuaternionf& q)
{
	return XrQuaternionf{ -q.x, -q.y, -q.z, q.w };
}

// Desk-like keyboard quad: 1.4 m ahead of and 0.55 m below the recentred head, tilted
// 35 degrees toward the player. App-space (OpenXR) coordinates; xr_offset is in FSO axes.
void keyboardPlace()
{
	kbPos = XrVector3f{ xr_offset.xyz.x, xr_offset.xyz.y - 0.55f, -xr_offset.xyz.z - 1.4f };
	const float half = -35.0f * 0.5f * 3.14159265f / 180.0f;
	kbQuat = XrQuaternionf{ std::sin(half), 0.0f, 0.0f, std::cos(half) };
}

// Aim ray of `hand` against the keyboard quad; u/v in 0..1 (v down)
bool keyboardHit(int hand, float& u, float& v)
{
	if (aimSpace[hand] == XR_NULL_HANDLE)
		return false;
	XrSpaceLocation loc{ XR_TYPE_SPACE_LOCATION };
	if (xrLocateSpace(aimSpace[hand], xr_space, xr_state.predictedDisplayTime, &loc) != XR_SUCCESS)
		return false;
	const XrSpaceLocationFlags need = XR_SPACE_LOCATION_POSITION_VALID_BIT | XR_SPACE_LOCATION_ORIENTATION_VALID_BIT;
	if ((loc.locationFlags & need) != need)
		return false;

	const XrQuaternionf inv = conjugate(kbQuat);
	const XrVector3f o = rotate(inv, XrVector3f{ loc.pose.position.x - kbPos.x, loc.pose.position.y - kbPos.y, loc.pose.position.z - kbPos.z });
	const XrVector3f d = rotate(inv, rotate(loc.pose.orientation, XrVector3f{ 0.0f, 0.0f, -1.0f }));
	if (d.z > -0.05f) // must point into the front face
		return false;
	const float t = -o.z / d.z;
	if (t <= 0.0f)
		return false;
	u = (o.x + t * d.x) / kbW + 0.5f;
	v = 0.5f - (o.y + t * d.y) / kbH;
	return u >= 0.0f && u <= 1.0f && v >= 0.0f && v <= 1.0f;
}

void typeText(const char* text)
{
	// static strings from the keyboard layout, so SDL may keep the pointer
	SDL_Event e{};
	e.type = SDL_EVENT_TEXT_INPUT;
	e.text.windowID = SDL_GetWindowID(os::getSDLMainWindow());
	e.text.text = text;
	SDL_PushEvent(&e);
}

void keyboardPress(int key, Uint64 now)
{
	const VrKeyKind kind = VrKeyboard_KeyKind(key);
	const char* text = VrKeyboard_Press(&kb, key, now);
	if (kind == VR_KEY_KIND_BACKSPACE) {
		pressKey(KEY_BACKSP);
		kbRepeatMs = now + 450;
	} else if (kind == VR_KEY_KIND_ENTER) {
		pressKey(KEY_ENTER);
	} else if (text) {
		typeText(text);
	}
	kbDirty = true;
}

// Menus: show/hide the keyboard, hover, typing. onKb[h] = that hand's ray is on the keyboard;
// held[h] = that hand's trigger press belongs to the keyboard (no mouse click for it).
void keyboardUpdate(float trigL, float trigR, bool onKb[2])
{
	const Uint64 now = SDL_GetTicks();
	const bool want = textFieldMs != 0 && now - textFieldMs < 300;
	if (want && !kbVisible) {
		VrKeyboard_Reset(&kb);
		keyboardPlace();
		kbDirty = true;
		QLOG("virtual keyboard shown");
	} else if (!want && kbVisible) {
		QLOG("virtual keyboard hidden");
	}
	kbVisible = want;

	const float trig[2] = { trigL, trigR };
	for (int h = 0; h < 2; h++) {
		int hover = VR_KB_NO_KEY;
		float u, v;
		onKb[h] = kbVisible && keyboardHit(h, u, v);
		if (onKb[h])
			hover = VrKeyboard_KeyAt(u, v);
		if (hover != kb.hover[h]) {
			kb.hover[h] = hover;
			kbDirty = true;
		}

		const bool down = trig[h] > (kbTrig[h] ? 0.4f : 0.6f);
		if (down && !kbTrig[h]) {
			kbHeld[h] = onKb[h];
			if (onKb[h] && hover != VR_KB_NO_KEY)
				keyboardPress(hover, now);
		} else if (!down) {
			kbHeld[h] = false;
		}
		kbTrig[h] = down;

		// hold Backspace to keep deleting
		if (down && kbHeld[h] && hover != VR_KB_NO_KEY && VrKeyboard_KeyKind(hover) == VR_KEY_KIND_BACKSPACE && now >= kbRepeatMs) {
			pressKey(KEY_BACKSP);
			kbRepeatMs = now + 70;
		}
	}

	if (kb.flash_key != VR_KB_NO_KEY && now >= kb.flash_until_ms) {
		kb.flash_key = VR_KB_NO_KEY;
		kbDirty = true;
	}
}

int sticks()
{
	if (stickLayout < 0) {
		stickLayout = os_config_read_uint(STICK_CONFIG_SECTION, STICK_CONFIG_KEY, VR_STICKS_JET) == VR_STICKS_CLASSIC ? VR_STICKS_CLASSIC : VR_STICKS_JET;
		QLOG("stick layout: %s", stickLayout == VR_STICKS_JET ? "jet" : "classic");
	}
	return stickLayout;
}

// name of the Touch stick that is the throttle lever in the current layout
const char* throttleStickName()
{
	return sticks() == VR_STICKS_JET ? "left stick" : "right stick";
}

// Controller setup panel in flight: a long press of the left Menu button opens it in front of
// the player (the mission keeps running; the ship holds its throttle and doesn't steer). Laser
// + trigger picks a stick layout (saved at once); a Menu tap or B closes it. Never in the menus.
constexpr float MENU_HOLD_SECONDS = 0.6f;
float menuDownSince = -1.0f;   // < 0: not held (flight only)
bool menuHoldUsed = false;     // this press already toggled the panel

void setupOpen(float trigL, float trigR)
{
	// chest height, 1.1 m ahead of the recentred head, tilted 20 degrees toward the player
	kbPos = XrVector3f{ xr_offset.xyz.x, xr_offset.xyz.y - 0.3f, -xr_offset.xyz.z - 1.1f };
	const float half = -20.0f * 0.5f * 3.14159265f / 180.0f;
	kbQuat = XrQuaternionf{ std::sin(half), 0.0f, 0.0f, std::cos(half) };
	suHover[LEFT] = suHover[RIGHT] = VR_SETUP_NONE;
	// a trigger already held when the panel opens doesn't click it
	suTrig[LEFT] = trigL > 0.4f;
	suTrig[RIGHT] = trigR > 0.4f;
	suVisible = suDirty = true;
	QLOG("controller setup panel opened");
}

void setupClose(const char* why)
{
	if (suVisible)
		QLOG("controller setup panel closed (%s)", why);
	suVisible = false;
}

// laser + trigger on the open panel (either hand)
void setupInput(float trigL, float trigR)
{
	const float trig[2] = { trigL, trigR };
	for (int h = 0; h < 2; h++) {
		float u, v;
		const int hover = keyboardHit(h, u, v) ? VrSetup_ButtonAt(u, v) : VR_SETUP_NONE;
		if (hover != suHover[h]) {
			suHover[h] = hover;
			suDirty = true;
		}
		const bool down = trig[h] > (suTrig[h] ? 0.4f : 0.6f);
		if (down && !suTrig[h] && hover != VR_SETUP_NONE && hover != sticks()) {
			stickLayout = hover;
			os_config_write_uint(STICK_CONFIG_SECTION, STICK_CONFIG_KEY, static_cast<unsigned int>(stickLayout));
			suDirty = true;
			QLOG("stick layout set to %s", stickLayout == VR_STICKS_JET ? "jet" : "classic");
		}
		suTrig[h] = down;
	}
}

} // namespace

void openxr_quest_text_field_active()
{
	textFieldMs = SDL_GetTicks();
	if (textFieldMs == 0)
		textFieldMs = 1;
}

bool openxr_quest_keyboard_visible()
{
	return kbVisible || suVisible;
}

bool openxr_quest_keyboard_render(uint8_t* rgba)
{
	if (!kbVisible) { // the controller setup panel on the keyboard's quad
		if (!suDirty)
			return false;
		VrSetup_Render(rgba, sticks(), suHover[LEFT], suHover[RIGHT]);
		suDirty = false;
		return true;
	}
	if (!kbDirty)
		return false;
	VrKeyboard_Render(&kb, rgba, 0, SDL_GetTicks());
	kbDirty = false;
	return true;
}

void openxr_quest_keyboard_pose(float pos[3], float quat[4], float size[2])
{
	pos[0] = kbPos.x;
	pos[1] = kbPos.y;
	pos[2] = kbPos.z;
	quat[0] = kbQuat.x;
	quat[1] = kbQuat.y;
	quat[2] = kbQuat.z;
	quat[3] = kbQuat.w;
	size[0] = kbW;
	size[1] = kbH;
}

bool hasPerfSettings = false;
bool hasPicoControllers = false; // XR_BD_controller_interaction (PICO runtimes)
bool hasLayerSettings = false;   // XR_FB_composition_layer_settings: sharper text on the quad layers

static int hudCanvasW = 0;

void openxr_quest_set_hud_canvas_w(int w)
{
	if (w > 0) {
		hudCanvasW = w;
		return;
	}
	// HUD text needs about twice the eye resolution to be readable on the HUD layer. XR2 Gen 1
	// headsets (Quest 2/Pro, PICO 4, Neo 3; "kona") get a bit less.
	char platform[PROP_VALUE_MAX] = {};
	__system_property_get("ro.board.platform", platform);
	hudCanvasW = (strcmp(platform, "kona") == 0) ? 1600 : 2048;
	char over[PROP_VALUE_MAX] = {};
	if (__system_property_get("debug.questvr.hudw", over) > 0 && atoi(over) >= 640)
		hudCanvasW = atoi(over);
	QLOG("HUD canvas width %d", hudCanvasW);
}

bool openxr_quest_test_flash()
{
	char v[PROP_VALUE_MAX] = {};
	return __system_property_get("debug.questvr.flash", v) > 0 && v[0] == '1';
}

float openxr_quest_hud_text_scale()
{
	// test override: setprop debug.questvr.hudtext 1.6
	char v[PROP_VALUE_MAX] = {};
	if (__system_property_get("debug.questvr.hudtext", v) > 0 && atof(v) >= 0.5)
		return static_cast<float>(atof(v));
	return 1.4f;
}

int openxr_quest_hud_canvas_w()
{
	return hudCanvasW > 0 ? hudCanvasW : gr_screen.max_w;
}

bool openxr_quest_has_layer_settings()
{
	return hasLayerSettings;
}

SCP_vector<const char*> openxr_quest_instance_extensions()
{
	// Only request what the runtime offers; an unknown extension fails xrCreateInstance
	SCP_vector<const char*> wanted = { XR_EXT_PERFORMANCE_SETTINGS_EXTENSION_NAME, "XR_BD_controller_interaction",
		"XR_FB_composition_layer_settings" };
	SCP_vector<const char*> out;

	uint32_t count = 0;
	if (xrEnumerateInstanceExtensionProperties(nullptr, 0, &count, nullptr) != XR_SUCCESS)
		return out;
	SCP_vector<XrExtensionProperties> props(count, XrExtensionProperties{ XR_TYPE_EXTENSION_PROPERTIES });
	xrEnumerateInstanceExtensionProperties(nullptr, count, &count, props.data());

	for (const char* w : wanted) {
		for (const auto& p : props) {
			if (!strcmp(p.extensionName, w)) {
				out.push_back(w);
				if (!strcmp(w, XR_EXT_PERFORMANCE_SETTINGS_EXTENSION_NAME))
					hasPerfSettings = true;
				else if (!strcmp(w, "XR_BD_controller_interaction"))
					hasPicoControllers = true;
				else if (!strcmp(w, "XR_FB_composition_layer_settings"))
					hasLayerSettings = true;
				break;
			}
		}
	}
	QLOG("optional OpenXR extensions: performance_settings %d, PICO controllers %d, layer settings %d",
		hasPerfSettings ? 1 : 0, hasPicoControllers ? 1 : 0, hasLayerSettings ? 1 : 0);
	return out;
}

static void setPerformanceLevels()
{
	if (!hasPerfSettings)
		return;
	PFN_xrPerfSettingsSetPerformanceLevelEXT setLevel = nullptr;
	if (xrGetInstanceProcAddr(xr_instance, "xrPerfSettingsSetPerformanceLevelEXT", (PFN_xrVoidFunction*)&setLevel) != XR_SUCCESS || !setLevel)
		return;
	// FSO renders the whole scene twice per frame on one thread: ask for the high clocks
	XrResult c = setLevel(xr_session, XR_PERF_SETTINGS_DOMAIN_CPU_EXT, XR_PERF_SETTINGS_LEVEL_SUSTAINED_HIGH_EXT);
	XrResult g = setLevel(xr_session, XR_PERF_SETTINGS_DOMAIN_GPU_EXT, XR_PERF_SETTINGS_LEVEL_SUSTAINED_HIGH_EXT);
	QLOG("performance levels: CPU %d, GPU %d", (int)c, (int)g);
}

void openxr_quest_init()
{
	handPath[LEFT] = path("/user/hand/left");
	handPath[RIGHT] = path("/user/hand/right");

	XrActionSetCreateInfo setInfo{ XR_TYPE_ACTION_SET_CREATE_INFO };
	strcpy(setInfo.actionSetName, "fso");
	strcpy(setInfo.localizedActionSetName, "FreeSpace Open");
	setInfo.priority = 0;
	XrResult r = xrCreateActionSet(xr_instance, &setInfo, &actionSet);
	if (r != XR_SUCCESS) {
		QLOG("xrCreateActionSet failed: %d", (int)r);
		return;
	}

	aimPose = makeAction("aim", "Aim", XR_ACTION_TYPE_POSE_INPUT, true);
	trigger = makeAction("trigger", "Trigger", XR_ACTION_TYPE_FLOAT_INPUT, true);
	grip = makeAction("grip", "Grip", XR_ACTION_TYPE_FLOAT_INPUT, true);
	stick = makeAction("stick", "Thumbstick", XR_ACTION_TYPE_VECTOR2F_INPUT, true);
	stickClick = makeAction("stick_click", "Thumbstick click", XR_ACTION_TYPE_BOOLEAN_INPUT, true);
	btnA = makeAction("a", "A", XR_ACTION_TYPE_BOOLEAN_INPUT, false);
	btnB = makeAction("b", "B", XR_ACTION_TYPE_BOOLEAN_INPUT, false);
	btnX = makeAction("x", "X", XR_ACTION_TYPE_BOOLEAN_INPUT, false);
	btnY = makeAction("y", "Y", XR_ACTION_TYPE_BOOLEAN_INPUT, false);
	btnMenu = makeAction("menu", "Menu", XR_ACTION_TYPE_BOOLEAN_INPUT, false);

	const XrActionSuggestedBinding bindings[] = {
		{ aimPose, path("/user/hand/left/input/aim/pose") },
		{ aimPose, path("/user/hand/right/input/aim/pose") },
		{ trigger, path("/user/hand/left/input/trigger/value") },
		{ trigger, path("/user/hand/right/input/trigger/value") },
		{ grip, path("/user/hand/left/input/squeeze/value") },
		{ grip, path("/user/hand/right/input/squeeze/value") },
		{ stick, path("/user/hand/left/input/thumbstick") },
		{ stick, path("/user/hand/right/input/thumbstick") },
		{ stickClick, path("/user/hand/left/input/thumbstick/click") },
		{ stickClick, path("/user/hand/right/input/thumbstick/click") },
		{ btnA, path("/user/hand/right/input/a/click") },
		{ btnB, path("/user/hand/right/input/b/click") },
		{ btnX, path("/user/hand/left/input/x/click") },
		{ btnY, path("/user/hand/left/input/y/click") },
		{ btnMenu, path("/user/hand/left/input/menu/click") },
	};
	XrInteractionProfileSuggestedBinding suggested{ XR_TYPE_INTERACTION_PROFILE_SUGGESTED_BINDING };
	suggested.interactionProfile = path("/interaction_profiles/oculus/touch_controller");
	suggested.countSuggestedBindings = sizeof(bindings) / sizeof(bindings[0]);
	suggested.suggestedBindings = bindings;
	r = xrSuggestInteractionProfileBindings(xr_instance, &suggested);
	if (r != XR_SUCCESS)
		QLOG("xrSuggestInteractionProfileBindings failed: %d", (int)r);

	// PICO controllers: same buttons under the same paths as Touch. Not fatal.
	if (hasPicoControllers) {
		for (const char* profile : { "/interaction_profiles/bytedance/pico4_controller",
		                             "/interaction_profiles/bytedance/pico4s_controller",
		                             "/interaction_profiles/bytedance/pico_neo3_controller" }) {
			suggested.interactionProfile = path(profile);
			XrResult pr = xrSuggestInteractionProfileBindings(xr_instance, &suggested);
			QLOG("PICO bindings %s: %s", profile, XR_SUCCEEDED(pr) ? "ok" : "not supported");
		}
	}

	for (int h = 0; h < 2; h++) {
		XrActionSpaceCreateInfo si{ XR_TYPE_ACTION_SPACE_CREATE_INFO, nullptr, aimPose, handPath[h], XrPosef{ XrQuaternionf{ 0, 0, 0, 1 }, XrVector3f{ 0, 0, 0 } } };
		xrCreateActionSpace(xr_session, &si, &aimSpace[h]);
	}

	XrSessionActionSetsAttachInfo attach{ XR_TYPE_SESSION_ACTION_SETS_ATTACH_INFO, nullptr, 1, &actionSet };
	r = xrAttachSessionActionSets(xr_session, &attach);
	if (r != XR_SUCCESS) {
		QLOG("xrAttachSessionActionSets failed: %d", (int)r);
		return;
	}

	actionsReady = true;
	createPad();
	setPerformanceLevels();
	QLOG("Touch controller input ready");
}

void openxr_quest_close()
{
	for (auto& s : aimSpace) {
		if (s != XR_NULL_HANDLE)
			xrDestroySpace(s);
		s = XR_NULL_HANDLE;
	}
	if (actionSet != XR_NULL_HANDLE)
		xrDestroyActionSet(actionSet);
	actionSet = XR_NULL_HANDLE;
	actionsReady = false;
}

void openxr_quest_update(bool stereo_frame)
{
	for (int k : pendingKeyUps)
		key_mark(k, 0, 0);
	pendingKeyUps.clear();

	if (!actionsReady)
		return;

	XrActiveActionSet active{ actionSet, XR_NULL_PATH };
	XrActionsSyncInfo sync{ XR_TYPE_ACTIONS_SYNC_INFO, nullptr, 1, &active };
	if (xrSyncActions(xr_session, &sync) != XR_SUCCESS)
		return; // not focused (system menu open etc.)

	const float trigL = getFloat(trigger, LEFT), trigR = getFloat(trigger, RIGHT);
	const float gripL = getFloat(grip, LEFT), gripR = getFloat(grip, RIGHT);
	const XrVector2f stL = getVec2(stick, LEFT), stR = getVec2(stick, RIGHT);
	const bool clickL = getBool(stickClick, handPath[LEFT]), clickR = getBool(stickClick, handPath[RIGHT]);
	const bool a = getBool(btnA), b = getBool(btnB), x = getBool(btnX), y = getBool(btnY);
	const bool menu = getBool(btnMenu);

	// death popup in flight: it is on the HUD layer, so point at that instead of flying
	const bool hudPointer = stereo_frame && popupdead_is_active();
	const bool flight = stereo_frame && !hudPointer;

	// Left Menu button. Menus: Escape on press. Flight: a tap (sent on release) is Escape (pause),
	// held MENU_HOLD_SECONDS opens the controller setup panel; while the panel is open a tap closes it.
	{
		const float nowS = static_cast<float>(SDL_GetTicks()) / 1000.0f;
		if (!flight) {
			if (menu && !prevMenu)
				pressKey(KEY_ESC);
			menuDownSince = -1.0f;
			setupClose("left flight");
		} else if (menu) {
			if (!prevMenu) {
				menuDownSince = nowS;
				menuHoldUsed = false;
			} else if (menuDownSince >= 0.0f && !menuHoldUsed && !suVisible && nowS - menuDownSince >= MENU_HOLD_SECONDS) {
				menuHoldUsed = true;
				setupOpen(trigL, trigR);
			}
		} else if (prevMenu && menuDownSince >= 0.0f) {
			if (!menuHoldUsed) {
				if (suVisible)
					setupClose("Menu");
				else
					pressKey(KEY_ESC);
			}
			menuDownSince = -1.0f;
		}
	}
	prevMenu = menu;

	if (flight) {
		// Flight: Touch -> virtual gamepad. Bindings: controlconfig (control_config_quest_touch_defaults)
		const float now = static_cast<float>(SDL_GetTicks()) / 1000.0f;
		if (lastUpdateSeconds < 0.0f && Player) {
			// entering flight: start the lever at the ship's current throttle
			throttleLever = std::max(0.0f, std::min(1.0f, Player->ci.forward_cruise_percent / 100.0f));
		}
		const float dt = (lastUpdateSeconds < 0.0f) ? 0.0f : std::min(0.1f, now - lastUpdateSeconds);
		lastUpdateSeconds = now;

		if (suVisible) {
			// controller setup panel open: nothing flies, the throttle lever stays where it is
			ringsReset();
			boostArmed = false;
			clickLDownSince = -1.0f;
			autopilotPulse = warpPulse = 0;
			setPadNeutral();
			setupInput(trigL, trigR);
			if (b && !prevB)
				setupClose("B");
			if (prevTrigger) {
				mouse_mark_button(MOUSE_LEFT_BUTTON, 0);
				prevTrigger = false;
			}
		} else {
			const bool shift = gripL > 0.5f;
			const bool comms = Player && (Player->flags & PLAYER_FLAGS_MSG_MODE);
			auto btn = [](SDL_GamepadButton b, bool down) {
				if (pad)
					SDL_SetJoystickVirtualButton(pad, b, down);
			};

			// right grip held = comms ring (the right stick then picks, not flies); a tap does nothing
			const bool gripRHeld = gripR > 0.5f;
			if (gripRHeld) {
				if (gripRDownSince < 0.0f)
					gripRDownSince = now;
				const bool wasOpen = rings[RIGHT].open;
				rings[RIGHT].open = now - gripRDownSince >= RIGHT_RING_DELAY;
				if (rings[RIGHT].open && !wasOpen && !comms) {
					commsOffset = 0;
					hud_squadmsg_toggle(); // open the comms menu: its first level fills the ring
				}
				if (rings[RIGHT].open)
					hud_squadmsg_keep_open();
			} else {
				gripRDownSince = -1.0f;
				rings[RIGHT].open = false;
			}
			commsRingBuild(comms || rings[RIGHT].open);
			rightPreview = !rings[RIGHT].open && comms && rings[RIGHT].count > 0;

			// left ring: open while the left grip is held (not while the comms menu is up)
			const bool radial = shift && !comms;

			// Stick layout (controller setup panel, long press of the left Menu button): one Touch stick flies (pitch + turn), the
			// other is the throttle lever (Y) and rolls (X). Jet: right stick flies; classic: left stick.
			// A stick that points into a radial menu (or the comms menu) doesn't fly meanwhile.
			const bool jet = sticks() == VR_STICKS_JET;
			const XrVector2f flyStick = jet ? stR : stL, thrStick = jet ? stL : stR;
			const bool leftBusy = comms || radial, rightBusy = gripRHeld;
			const bool flyBusy = jet ? rightBusy : leftBusy, thrBusy = jet ? leftBusy : rightBusy;

			// throttle stick Y: throttle lever (full sweep in about one second). Afterburner detent:
			// lever at full + stick pushed again.
			const float thr = thrBusy ? 0.0f : thrStick.y;
			if (thr < 0.5f)
				boostArmed = throttleLever >= 0.999f;
			const bool boost = boostArmed && thr > 0.85f;
			if (!boost && std::fabs(thr) > 0.15f)
				throttleLever = std::max(0.0f, std::min(1.0f, throttleLever + thr * dt));
			rings[LEFT].open = radial;
			if (rings[LEFT].open)
				ringSelect(rings[LEFT], stL);
			if (rings[RIGHT].open)
				ringSelect(rings[RIGHT], stR);
			ringRelease(rings[LEFT]);
			commsRingRelease(comms);
			{
				// test hook: `adb shell setprop debug.questvr.comms open` opens the comms menu, `... <n>`
				// picks MsgItems entry n (as the ring does); acts once per new value. See the log (right ring: ...).
				static SCP_string lastComms;
				char v[PROP_VALUE_MAX] = {};
				__system_property_get("debug.questvr.comms", v);
				if (lastComms != v) {
					lastComms = v;
					if (!strcmp(v, "open") && !comms)
						hud_squadmsg_toggle();
					else if (v[0] >= '0' && v[0] <= '9' && comms) {
						QLOG("comms test hook: pick %d", atoi(v));
						Hud_set_lua_key(atoi(v));
					}
				}
			}
			{
				// test hook: `adb shell setprop debug.questvr.radial <item>` shows the ring with the item
				// highlighted (-1 = none); `setprop debug.questvr.radial ""` hides it again. Shown only,
				// never triggered.
				char v[PROP_VALUE_MAX] = {};
				if (__system_property_get("debug.questvr.radial", v) > 0) {
					const int h = LEFT;
					Ring& r = rings[h];
					if (!r.prevOpen) {
						r.open = true;
						r.sel = std::max(-1, std::min(r.count - 1, atoi(v)));
					}
				}
			}

			// comms menu open: left stick up/down moves the selection, a trigger or A picks it
			bool commsUp = false, commsDown = false;
			if (comms) {
				commsUp = stL.y > 0.6f && !prevCommsUp;
				commsDown = stL.y < -0.6f && !prevCommsDown;
			}
			prevCommsUp = comms && stL.y > 0.6f;
			prevCommsDown = comms && stL.y < -0.6f;

			if (pad) {
				// the left stick points into the radial menu while it is open, so it doesn't steer then
				// pad left stick = pitch + turn, pad right X = roll, pad right Y = throttle lever
				SDL_SetJoystickVirtualAxis(pad, SDL_GAMEPAD_AXIS_LEFTX, flyBusy ? 0 : axisValue(flyStick.x));
				SDL_SetJoystickVirtualAxis(pad, SDL_GAMEPAD_AXIS_LEFTY, flyBusy ? 0 : axisValue(-flyStick.y));
				SDL_SetJoystickVirtualAxis(pad, SDL_GAMEPAD_AXIS_RIGHTX, thrBusy ? 0 : axisValue(thrStick.x));
				// absolute throttle axis: up (-32767) = full speed, down (+32767) = stop
				SDL_SetJoystickVirtualAxis(pad, SDL_GAMEPAD_AXIS_RIGHTY, axisValue(1.0f - 2.0f * throttleLever));
				SDL_SetJoystickVirtualAxis(pad, SDL_GAMEPAD_AXIS_LEFT_TRIGGER, comms ? 0 : triggerValue(trigL));
				SDL_SetJoystickVirtualAxis(pad, SDL_GAMEPAD_AXIS_RIGHT_TRIGGER, comms ? 0 : triggerValue(trigR));
			}

			const bool normal = !comms;
			btn(SDL_GAMEPAD_BUTTON_SOUTH, normal && a);
			btn(SDL_GAMEPAD_BUTTON_EAST, normal && b);
			// left grip works as Shift too: X pressed while the grip is held = missile double fire
			// (pad LEFT_PADDLE2 = Cycle Secondary Weapon Firing Rate, Shift-/) instead of next missile;
			// decided when X goes down, so letting go of the grip first doesn't switch the missile
			static bool xShifted = false;
			if (x && !prevX)
				xShifted = shift;
			btn(SDL_GAMEPAD_BUTTON_WEST, normal && x && !xShifted);
			btn(SDL_GAMEPAD_BUTTON_LEFT_PADDLE2, normal && x && xShifted);
			btn(SDL_GAMEPAD_BUTTON_NORTH, normal && y);
			// left stick click: short tap = autopilot (pad LEFT_STICK), held for WARP_HOLD_SECONDS = warp out
			if (normal && !radial && clickL) {
				if (clickLDownSince < 0.0f) {
					clickLDownSince = now;
					clickLWarpSent = false;
				} else if (!clickLWarpSent && now - clickLDownSince >= WARP_HOLD_SECONDS) {
					clickLWarpSent = true;
					warpPulse = 2;
				}
			} else {
				if (clickLDownSince >= 0.0f && !clickLWarpSent && !clickL)
					autopilotPulse = 2;
				clickLDownSince = -1.0f;
			}
			btn(SDL_GAMEPAD_BUTTON_LEFT_STICK, autopilotPulse > 0);
			btn(SDL_GAMEPAD_BUTTON_MISC3, warpPulse > 0);
			if (autopilotPulse > 0)
				autopilotPulse--;
			if (warpPulse > 0)
				warpPulse--;
			btn(SDL_GAMEPAD_BUTTON_RIGHT_STICK, normal && !gripRHeld && clickR);
			btn(SDL_GAMEPAD_BUTTON_RIGHT_SHOULDER, normal && boost); // afterburner: throttle push at full throttle

			// ring pad buttons (one short press each); Y also closes an open comms menu
			for (auto& r : rings) {
				for (int i = 0; i < r.count; i++) {
					if (r.items[i].button < 0)
						continue;
					bool down = r.pulse > 0 && r.pulseItem == i;
					if (r.items[i].button == SDL_GAMEPAD_BUTTON_RIGHT_PADDLE2)
						down = down || (comms && y);
					btn(static_cast<SDL_GamepadButton>(r.items[i].button), down);
				}
				if (r.pulse > 0 && --r.pulse == 0)
					r.pulseItem = -1;
			}

			// comms menu
			btn(SDL_GAMEPAD_BUTTON_DPAD_UP, commsUp);
			btn(SDL_GAMEPAD_BUTTON_DPAD_DOWN, commsDown);
			btn(SDL_GAMEPAD_BUTTON_DPAD_RIGHT, comms && (a || trigL > 0.6f || trigR > 0.6f));

			if (prevTrigger) {
				mouse_mark_button(MOUSE_LEFT_BUTTON, 0);
				prevTrigger = false;
			}
		}
		kbVisible = false;
	} else {
		// Menus: neutral pad, laser pointer drives the mouse
		lastUpdateSeconds = -1.0f;
		boostArmed = false;
		clickLDownSince = -1.0f;
		autopilotPulse = warpPulse = 0;
		ringsReset();
		setPadNeutral();

		// the hand that pulls its trigger takes over the pointer
		if (trigL > 0.6f && trigR < 0.3f)
			pointerHand = LEFT;
		else if (trigR > 0.6f && trigL < 0.3f)
			pointerHand = RIGHT;

		// virtual keyboard first: a ray on the keyboard neither moves the mouse nor clicks
		bool onKb[2] = { false, false };
		if (hudPointer)
			kbVisible = false;
		else
			keyboardUpdate(trigL, trigR, onKb);

		float mx, my;
		if (!onKb[pointerHand] && (hudPointer ? pointerHitHud(pointerHand, mx, my) : pointerHit(pointerHand, mx, my)))
			mouse_event(mx, my, 0.0f, 0.0f);

		const float mouseTrig = std::max(kbHeld[LEFT] ? 0.0f : trigL, kbHeld[RIGHT] ? 0.0f : trigR);
		const bool down = mouseTrig > (prevTrigger ? 0.4f : 0.6f);
		if (down != prevTrigger)
			mouse_mark_button(MOUSE_LEFT_BUTTON, down ? 1 : 0);
		prevTrigger = down;

		if (a && !prevA)
			pressKey(KEY_ENTER);
		if (b && !prevB)
			pressKey(KEY_ESC);
	}
	prevA = a;
	prevB = b;
	prevX = x;
	prevY = y;
}

// How to do a control on the Touch controllers, for the training hints ("Press $T$"): a button
// name, a radial menu item or a throttle position; nullptr = no controller equivalent.
const char* openxr_quest_control_hint(int control, int scancode)
{
	static SCP_string out;
	auto ringHint = [](int hand, const RadialItem& it) {
		out = it.label;
		// "Flood-\nlight" -> "Floodlight", "Next\ntarget" -> "Next target"
		SCP_string s;
		for (char ch : out) {
			if (ch == '\n' && !s.empty() && s.back() == '-')
				s.pop_back();
			else
				s += (ch == '\n') ? ' ' : ch;
		}
		out = s;
		out += hand == LEFT ? " (left grip ring)" : " (right grip ring)";
		return out.c_str();
	};
	if (control >= 0 && control < static_cast<int>(Control_config.size())) {
		switch (control) {
		case FORWARD_THRUST: out = SCP_string(throttleStickName()) + " up (throttle)"; return out.c_str();
		case REVERSE_THRUST: out = SCP_string(throttleStickName()) + " down (throttle)"; return out.c_str();
		case ZERO_THROTTLE: out = SCP_string(throttleStickName()) + " all the way down"; return out.c_str();
		case MAX_THROTTLE: out = SCP_string(throttleStickName()) + " all the way up"; return out.c_str();
		case ONE_THIRD_THROTTLE: out = SCP_string(throttleStickName()) + " to one third"; return out.c_str();
		case TWO_THIRDS_THROTTLE: out = SCP_string(throttleStickName()) + " to two thirds"; return out.c_str();
		case SQUADMSG_MENU: return "right grip (hold): comms ring";
		case AFTERBURNER: out = SCP_string(throttleStickName()) + " forward again at full throttle (hold)"; return out.c_str();
		case END_MISSION: return "left stick click (hold 1 s)";
		default: break;
		}
		const auto& cc = Control_config[control];
		auto joyBtn = [&cc](int b) {
			for (const CC_bind* x : { &cc.first, &cc.second })
				if (x->get_cid() == CID_JOY0 && !(x->get_flags() & CCF_AXIS) && x->get_btn() == b)
					return true;
			return false;
		};
		auto keyBind = [&cc](int k) {
			for (const CC_bind* x : { &cc.first, &cc.second })
				if (x->get_cid() == CID_KEYBOARD && x->get_btn() == k)
					return true;
			return false;
		};
		static const struct { int btn; const char* name; } direct[] = {
			{ SDL_GAMEPAD_BUTTON_COUNT + 1, "right trigger" },
			{ SDL_GAMEPAD_BUTTON_COUNT + 0, "left trigger" },
			{ SDL_GAMEPAD_BUTTON_SOUTH, "A" },
			{ SDL_GAMEPAD_BUTTON_EAST, "B" },
			{ SDL_GAMEPAD_BUTTON_WEST, "X" },
			{ SDL_GAMEPAD_BUTTON_NORTH, "Y" },
			{ SDL_GAMEPAD_BUTTON_LEFT_PADDLE2, "left grip (hold) + X" },
			{ SDL_GAMEPAD_BUTTON_LEFT_STICK, "left stick click" },
			{ SDL_GAMEPAD_BUTTON_RIGHT_STICK, "right stick click" },
			{ SDL_GAMEPAD_BUTTON_MISC3, "left stick click (hold 1 s)" },
		};
		for (const auto& d : direct)
			if (joyBtn(d.btn))
				return d.name;
		if (joyBtn(SDL_GAMEPAD_BUTTON_RIGHT_SHOULDER))
			return "throttle stick forward again at full throttle (hold)";
		for (int h = 0; h < 2; h++)
			for (int i = 0; i < rings[h].count; i++) {
				const RadialItem& it = rings[h].items[i];
				if ((it.button >= 0 && joyBtn(it.button)) || (it.key && keyBind(it.key)) || (it.key2 && keyBind(it.key2)))
					return ringHint(h, it);
			}
	}
	if (scancode > 0)
		for (int h = 0; h < 2; h++)
			for (int i = 0; i < rings[h].count; i++) {
				const RadialItem& it = rings[h].items[i];
				if (it.key == scancode || it.key2 == scancode)
					return ringHint(h, it);
			}
	return nullptr;
}

bool openxr_quest_radial_visible(int hand)
{
	return rings[hand].open || (hand == RIGHT && rightPreview);
}

bool openxr_quest_radial_render(int hand, uint8_t* rgba, bool force)
{
	Ring& r = rings[hand];
	if (!force && r.drawnSel == r.sel && r.drawnGen == r.gen)
		return false;
	const char* labels[32];
	for (int i = 0; i < r.count && i < 32; i++)
		labels[i] = r.items[i].label;
	VrRadial_RenderDim(rgba, labels, r.dim, std::min(r.count, 32), r.sel);
	r.drawnSel = r.sel;
	r.drawnGen = r.gen;
	return true;
}

bool openxr_quest_radial_pose(int hand, float pos[3], float quat[4], float size[2])
{
	// above the controller, turned to face the head
	XrVector3f p;
	char testProp[PROP_VALUE_MAX] = {};
	if (__system_property_get("debug.questvr.radial", testProp) > 0) {
		// test hook (see openxr_quest_update): 45 cm in front of the head, a bit to the side and down
		const XrVector3f f = rotate(xr_views[0].pose.orientation, XrVector3f{ hand == LEFT ? -0.12f : 0.12f, -0.08f, -0.45f });
		p = XrVector3f{ xr_views[0].pose.position.x + f.x, xr_views[0].pose.position.y + f.y, xr_views[0].pose.position.z + f.z };
	} else {
		if (aimSpace[hand] == XR_NULL_HANDLE)
			return false;
		XrSpaceLocation loc{ XR_TYPE_SPACE_LOCATION };
		if (xrLocateSpace(aimSpace[hand], xr_space, xr_state.predictedDisplayTime, &loc) != XR_SUCCESS)
			return false;
		if (!(loc.locationFlags & XR_SPACE_LOCATION_POSITION_VALID_BIT))
			return false;
		const XrVector3f fwd = rotate(loc.pose.orientation, XrVector3f{ 0.0f, 0.0f, -1.0f });
		p = XrVector3f{ loc.pose.position.x + fwd.x * 0.04f, loc.pose.position.y + 0.11f, loc.pose.position.z + fwd.z * 0.04f };
	}
	const XrVector3f head{ (xr_views[0].pose.position.x + xr_views[1].pose.position.x) * 0.5f,
		(xr_views[0].pose.position.y + xr_views[1].pose.position.y) * 0.5f,
		(xr_views[0].pose.position.z + xr_views[1].pose.position.z) * 0.5f };
	XrVector3f n{ head.x - p.x, head.y - p.y, head.z - p.z };
	const float len = std::sqrt(n.x * n.x + n.y * n.y + n.z * n.z);
	if (len < 0.01f)
		return false;
	n = XrVector3f{ n.x / len, n.y / len, n.z / len };
	// quad normal (+z) toward the head: pitch about X, then yaw about Y
	const float pitch = -std::asin(std::max(-1.0f, std::min(1.0f, n.y)));
	const float yaw = std::atan2(n.x, n.z);
	const float sx = std::sin(pitch * 0.5f), cx = std::cos(pitch * 0.5f);
	const float sy = std::sin(yaw * 0.5f), cy = std::cos(yaw * 0.5f);
	pos[0] = p.x;
	pos[1] = p.y;
	pos[2] = p.z;
	quat[0] = cy * sx;
	quat[1] = cx * sy;
	quat[2] = -sy * sx;
	quat[3] = cy * cx;
	size[0] = 0.26f;
	size[1] = 0.26f * VR_RADIAL_H / VR_RADIAL_W;
	return true;
}

#else

SCP_vector<const char*> openxr_quest_instance_extensions() { return {}; }
bool openxr_quest_radial_visible(int) { return false; }
const char* openxr_quest_control_hint(int, int) { return nullptr; }
bool openxr_quest_has_layer_settings() { return false; }
void openxr_quest_set_hud_canvas_w(int) {}
int openxr_quest_hud_canvas_w() { return gr_screen.max_w; }
float openxr_quest_hud_text_scale() { return 1.0f; }
bool openxr_quest_test_flash() { return false; }
bool openxr_quest_radial_render(int, uint8_t*, bool) { return false; }
bool openxr_quest_radial_pose(int, float[3], float[4], float[2]) { return false; }
bool openxr_quest_hud_begin() { return false; }
float openxr_quest_hud_half_fov() { return 0.0f; }
void openxr_quest_hud_end() {}
void openxr_quest_init() {}
void openxr_quest_close() {}
void openxr_quest_update(bool) {}
void openxr_quest_text_field_active() {}
bool openxr_quest_keyboard_visible() { return false; }
bool openxr_quest_keyboard_render(uint8_t*) { return false; }
void openxr_quest_keyboard_pose(float[3], float[4], float[2]) {}

#endif
