export const DOOR_COLORS = [
  { id: "blue", label: "Blue", light: "#2563eb", dark: "#60a5fa", lightBg: "#dbeafe", darkBg: "#172554" },
  { id: "teal", label: "Teal", light: "#0d9488", dark: "#2dd4bf", lightBg: "#ccfbf1", darkBg: "#134e4a" },
  { id: "green", label: "Green", light: "#16a34a", dark: "#4ade80", lightBg: "#dcfce7", darkBg: "#052e16" },
  { id: "amber", label: "Amber", light: "#d97706", dark: "#fbbf24", lightBg: "#fef3c7", darkBg: "#451a03" },
  { id: "orange", label: "Orange", light: "#ea580c", dark: "#fb923c", lightBg: "#ffedd5", darkBg: "#431407" },
  { id: "red", label: "Red", light: "#dc2626", dark: "#f87171", lightBg: "#fee2e2", darkBg: "#450a0a" },
  { id: "purple", label: "Purple", light: "#7c3aed", dark: "#a78bfa", lightBg: "#ede9fe", darkBg: "#2e1065" },
  { id: "pink", label: "Pink", light: "#db2777", dark: "#f472b6", lightBg: "#fce7f3", darkBg: "#500724" },
  { id: "slate", label: "Slate", light: "#475569", dark: "#94a3b8", lightBg: "#e2e8f0", darkBg: "#1e293b" },
] as const;

export type DoorColor = (typeof DOOR_COLORS)[number]["id"];
export const DEFAULT_DOOR_COLOR: DoorColor = "blue";

export const DOOR_ICONS = [
  { id: "garage", label: "Garage" },
  { id: "car", label: "Car" },
  { id: "home", label: "Home" },
  { id: "warehouse", label: "Warehouse" },
  { id: "workshop", label: "Workshop" },
  { id: "gate", label: "Gate" },
  { id: "bike", label: "Bike" },
  { id: "key", label: "Key" },
] as const;

export type DoorIcon = (typeof DOOR_ICONS)[number]["id"];
export const DEFAULT_DOOR_ICON: DoorIcon = "garage";

const COLOR_MAP = new Map<string, (typeof DOOR_COLORS)[number]>(DOOR_COLORS.map((c) => [c.id, c]));
const ICON_SET = new Set<string>(DOOR_ICONS.map((i) => i.id));

export function normalizeDoorColor(value?: string): DoorColor {
  return value && COLOR_MAP.has(value) ? (value as DoorColor) : DEFAULT_DOOR_COLOR;
}

export function normalizeDoorIcon(value?: string): DoorIcon {
  return value && ICON_SET.has(value) ? (value as DoorIcon) : DEFAULT_DOOR_ICON;
}

export function doorColorSpec(color?: string) {
  return COLOR_MAP.get(normalizeDoorColor(color)) ?? DOOR_COLORS[0];
}

const ICON_PATHS: Record<DoorIcon, string> = {
  garage:
    "M20 9V20H18V11H6V20H4V9L12 3L20 9ZM8 13H16V15H8V13ZM8 17H16V19H8V17Z",
  car:
    "M18.92 6.01C18.72 5.42 18.16 5 17.5 5H6.5C5.84 5 5.29 5.42 5.08 6.01L3 12V20C3 20.55 3.45 21 4 21H5C5.55 21 6 20.55 6 20V19H18V20C18 20.55 18.45 21 19 21H20C20.55 21 21 20.55 21 20V12L18.92 6.01ZM6.85 7H17.14L18.22 10H5.78L6.85 7ZM19 17H5V12H19V17ZM7.5 13C6.67 13 6 13.67 6 14.5S6.67 16 7.5 16 9 15.33 9 14.5 8.33 13 7.5 13ZM16.5 13C15.67 13 15 13.67 15 14.5S15.67 16 16.5 16 18 15.33 18 14.5 17.33 13 16.5 13Z",
  home:
    "M12 3L2 12H5V20H10V14H14V20H19V12H22L12 3Z",
  warehouse:
    "M22 21V7L12 3L2 7V21H7V11H17V21H22ZM9 19H11V17H9V19ZM13 19H15V17H13V19ZM9 15H11V13H9V15ZM13 15H15V13H13V15Z",
  workshop:
    "M22.7 19L13.6 9.9C14.5 7.6 14 4.9 12.1 3C10.1 1 7.1 0.6 4.7 1.7L9 6L6 9L1.6 4.7C0.4 7.1 0.9 10.1 2.9 12.1C4.8 14 7.5 14.5 9.8 13.6L18.9 22.7C19.3 23.1 19.9 23.1 20.3 22.7L22.6 20.4C23.1 20 23.1 19.3 22.7 19Z",
  gate:
    "M3 5V19H5V16H9V19H11V5H9V8H5V5H3ZM5 10H9V14H5V10ZM13 5V19H15V16H19V19H21V5H19V8H15V5H13ZM15 10H19V14H15V10Z",
  bike:
    "M5 20.5C2.5 20.5 0.5 18.5 0.5 16C0.5 13.5 2.5 11.5 5 11.5C7.5 11.5 9.5 13.5 9.5 16C9.5 18.5 7.5 20.5 5 20.5ZM5 13.5C3.6 13.5 2.5 14.6 2.5 16C2.5 17.4 3.6 18.5 5 18.5C6.4 18.5 7.5 17.4 7.5 16C7.5 14.6 6.4 13.5 5 13.5ZM19 20.5C16.5 20.5 14.5 18.5 14.5 16C14.5 13.5 16.5 11.5 19 11.5C21.5 11.5 23.5 13.5 23.5 16C23.5 18.5 21.5 20.5 19 20.5ZM19 13.5C17.6 13.5 16.5 14.6 16.5 16C16.5 17.4 17.6 18.5 19 18.5C20.4 18.5 21.5 17.4 21.5 16C21.5 14.6 20.4 13.5 19 13.5ZM14.8 10L12.9 6H15.5V4H10.5V6H11.5L13 9.2L9.2 13.5L7.6 9H9V7H5V9H6.2L8.4 15.2L10.3 15.2L14 11L16.3 15.5L18.1 14.6L14.8 10Z",
  key:
    "M12.65 10C11.83 7.67 9.61 6 7 6C3.69 6 1 8.69 1 12C1 15.31 3.69 18 7 18C9.61 18 11.83 16.33 12.65 14H17V18H21V14H23V10H12.65ZM7 14C5.9 14 5 13.1 5 12C5 10.9 5.9 10 7 10C8.1 10 9 10.9 9 12C9 13.1 8.1 14 7 14Z",
};

const SVG_NS = "http://www.w3.org/2000/svg";

export function createDoorIconSvg(icon?: string, className = "door-icon-svg"): SVGSVGElement {
  const normalized = normalizeDoorIcon(icon);
  const svg = document.createElementNS(SVG_NS, "svg");
  svg.setAttribute("viewBox", "0 0 24 24");
  svg.setAttribute("aria-hidden", "true");
  svg.setAttribute("focusable", "false");
  svg.setAttribute("class", className);
  const path = document.createElementNS(SVG_NS, "path");
  path.setAttribute("fill", "currentColor");
  path.setAttribute("d", ICON_PATHS[normalized]);
  svg.append(path);
  return svg;
}

export function createSettingsIconSvg(className = "settings-icon-svg"): SVGSVGElement {
  const svg = document.createElementNS(SVG_NS, "svg");
  svg.setAttribute("viewBox", "0 0 24 24");
  svg.setAttribute("aria-hidden", "true");
  svg.setAttribute("focusable", "false");
  svg.setAttribute("class", className);
  const path = document.createElementNS(SVG_NS, "path");
  path.setAttribute("fill", "currentColor");
  path.setAttribute(
    "d",
    "M19.14 12.94C19.18 12.64 19.2 12.33 19.2 12C19.2 11.68 19.18 11.36 19.13 11.06L21.16 9.48C21.34 9.34 21.39 9.07 21.28 8.87L19.36 5.55C19.24 5.33 18.99 5.26 18.77 5.33L16.38 6.29C15.88 5.91 15.35 5.59 14.76 5.35L14.4 2.81C14.36 2.57 14.16 2.4 13.92 2.4H10.08C9.84 2.4 9.65 2.57 9.61 2.81L9.25 5.35C8.66 5.59 8.12 5.92 7.63 6.29L5.24 5.33C5.02 5.25 4.77 5.33 4.65 5.55L2.74 8.87C2.62 9.08 2.66 9.34 2.86 9.48L4.89 11.06C4.84 11.36 4.8 11.69 4.8 12C4.8 12.31 4.82 12.64 4.87 12.94L2.84 14.52C2.66 14.66 2.61 14.93 2.72 15.13L4.64 18.45C4.76 18.67 5.01 18.74 5.23 18.67L7.62 17.71C8.12 18.09 8.65 18.41 9.24 18.65L9.6 21.19C9.65 21.43 9.84 21.6 10.08 21.6H13.92C14.16 21.6 14.36 21.43 14.39 21.19L14.75 18.65C15.34 18.41 15.88 18.09 16.37 17.71L18.76 18.67C18.98 18.75 19.23 18.67 19.35 18.45L21.27 15.13C21.39 14.91 21.34 14.66 21.15 14.52L19.14 12.94ZM12 15.6C10.02 15.6 8.4 13.98 8.4 12C8.4 10.02 10.02 8.4 12 8.4C13.98 8.4 15.6 10.02 15.6 12C15.6 13.98 13.98 15.6 12 15.6Z"
  );
  svg.append(path);
  return svg;
}
