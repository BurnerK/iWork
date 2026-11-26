---
version: alpha
name: Cohere-design-analysis
description: A white and cool-gray interface with 22px primary cards, CohereText display type, and Unica77 UI text.

colors:
  primary: "#17171c"
  primary-hover: "#333337"
  cohere-black: "#000000"
  ink: "#212121"
  canvas: "#ffffff"
  snow: "#fafafa"
  hairline: "#d9d9dd"
  border-light: "#e5e7eb"
  card-border: "#f2f2f2"
  muted: "#93939f"
  action-blue: "#1863dc"
  focus-blue: "rgba(76, 110, 230, 0.5)"
  error: "#b30000"

typography:
  text-title:
    fontFamily: Unica77 Cohere Web
    fontSize: 1.5rem
    fontWeight: 400
    lineHeight: 1.2
  text-body:
    fontFamily: Unica77 Cohere Web
    fontSize: 1rem
    fontWeight: 400
    lineHeight: 1.5
  text-ui:
    fontFamily: Unica77 Cohere Web
    fontSize: 0.875rem
    fontWeight: 400
    lineHeight: 1.4

rounded:
  xs: 4px
  sm: 8px
  md: 16px
  feature: 20px
  lg: 22px
  pill: 9999px

spacing:
  xxs: 2px
  xs: 6px
  sm: 8px
  compact: 10px
  md: 12px
  lg: 16px
  relaxed: 20px
  card: 22px
  xl: 24px
  generous: 28px
  xxl: 32px
  wide: 36px
  section-min: 40px
  section: 56px
  section-wide: 60px

layout:
  mobile: 425px
  large-mobile: 640px
  tablet: 768px
  desktop: 1024px
  large-desktop: 1440px
  max-container: 2560px

components:
  button-primary:
    backgroundColor: "{colors.primary}"
    textColor: "{colors.canvas}"
    typography: "{typography.text-ui}"
    rounded: "{rounded.pill}"
  button-secondary:
    backgroundColor: transparent
    textColor: "{colors.cohere-black}"
    typography: "{typography.text-ui}"
  button-primary-hover:
    backgroundColor: "{colors.primary-hover}"
    textColor: "{colors.canvas}"
  button-secondary-hover:
    backgroundColor: "{colors.card-border}"
    textColor: "{colors.ink}"
  focus-outline:
    color: "{colors.action-blue}"
    width: 2px
  input-focus:
    outlineColor: "{colors.action-blue}"
    outlineWidth: 2px
    outlineOffset: -1px
  primary-card:
    backgroundColor: "{colors.canvas}"
    borderColor: "{colors.card-border}"
    borderWidth: 1px
    rounded: "{rounded.lg}"
    padding: "{spacing.xl}"
  dialog:
    backgroundColor: "{colors.canvas}"
    rounded: "{rounded.sm}"
---

# Design System: Cohere

Use only the tokens in the YAML front matter. Follow the documented type scale, spacing and alignment exceptions. Define hover, focus and disabled states for interactive elements. Apply the Do’s and Don’ts in section 7 to every component.

## 1. Visual Theme & Atmosphere

Cohere's interface is a polished enterprise command deck — confident, clean, and designed to make AI feel like serious infrastructure rather than a consumer toy. The experience lives on a bright white canvas where content is organized into generously rounded cards (22px radius) that create an organic, cloud-like containment language. This is a site that speaks to CTOs and enterprise architects: professional without being cold, sophisticated without being intimidating.

The design language bridges two worlds with a dual-typeface system: CohereText, a custom display serif with tight tracking, gives headlines the gravitas of a technology manifesto, while Unica77 Cohere Web handles all body and UI text with geometric Swiss precision. This serif/sans pairing creates a "confident authority meets engineering clarity" personality that perfectly reflects an enterprise AI platform.

Color is used with extreme restraint — the interface is almost entirely black-and-white with cool gray borders (`#d9d9dd`, `#e5e7eb`). Purple-violet appears only in photographic hero bands, gradient sections, and the interactive blue (`#1863dc`) that signals hover and focus states. This chromatic restraint means that when color DOES appear — in product screenshots, enterprise photography, and the deep purple section — it carries maximum visual weight.

**Key Characteristics:**
- Bright white canvas with cool gray containment borders
- 22px signature border-radius — the distinctive "Cohere card" roundness
- Dual custom typeface: CohereText (display serif) + Unica77 (body sans)
- Enterprise-grade chromatic restraint: black, white, cool grays, minimal purple-blue accent
- Deep purple/violet hero sections providing dramatic contrast
- Ghost buttons with the same light-gray hover surface as navigation controls
- Enterprise photography showing diverse real-world applications
- CohereMono for code and technical labels with uppercase transforms

## 2. Color Palette & Roles

### Primary
- **Cohere Black** (`#000000`): Primary headline text and maximum-emphasis elements.
- **Near Black** (`#212121`): Standard body link color — slightly softer than pure black.
- **Deep Dark** (`#17171c`): A blue-tinted near-black for navigation and dark-section text.
- **Dark Gray** (`#333337`). Hover background for enabled dark solid buttons.

### Secondary & Accent
- **Interaction Blue** (`#1863dc`): The primary interactive accent — appears in focus states and link accents. The sole chromatic action color.
- **Ring Blue** (`#4c6ee6` at 50%): Tailwind ring color for keyboard focus indicators.

### Surface & Background
- **Pure White** (`#ffffff`): The primary page background and card surface.
- **Snow** (`#fafafa`): Subtle elevated surfaces and light-section backgrounds.
- **Lightest Gray** (`#f2f2f2`). Card borders, subtle containment lines, and the hover surface for secondary buttons and navigation controls.

### Neutrals & Text
- **Muted Slate** (`#93939f`): De-emphasized footer links and tertiary text — a cool-toned gray with a slight blue-violet tint.
- **Border Cool** (`#d9d9dd`): Standard section and list-item borders — a cool, slightly purple-tinted gray.
- **Border Light** (`#e5e7eb`): Lighter border variant — Tailwind's standard gray-200.

### Gradient System
- **Purple-Violet Hero Band**: Deep purple gradient sections that create dramatic contrast against the white canvas. These appear as full-width bands housing product screenshots and key messaging.
- **Dark Footer Gradient**: The page transitions through deep purple/charcoal to the black footer, creating a "dusk" effect.

## 3. Typography Rules

### Font Family
- **Display**: `CohereText`, with fallbacks: `Space Grotesk, Inter, ui-sans-serif, system-ui`
- **Body / UI**: `Unica77 Cohere Web`, with fallbacks: `Inter, Arial, ui-sans-serif, system-ui`
- **Code**: `CohereMono`, with fallbacks: `Arial, ui-sans-serif, system-ui`
- **Icons**: `CohereIconDefault` (custom icon font)

### Hierarchy

| CSS token | Size at the default browser setting | Use |
|-----------|-------------------------------------|-----|
| `--text-ui` | 14px (0.875rem) | Workspace top bar, sidebar, buttons, menus, composer toolbar, and supporting text |
| `--text-body` | 16px (1rem) | Body text, messages, editable fields, and section headings |
| `--text-title` | 24px (1.5rem) | Page and document titles, including sign-in and password pages |

### Principles

- Use the same three tokens across desktop and mobile. Sizes in rem follow the browser's default font size.
- Use weight 400 for body text and weight 500 for section headings or emphasized controls. Markdown code inherits its surrounding size.
- Sign-in and password page titles use CohereText at the title size. Workspace navigation uses the UI size throughout.

## 4. Component Stylings

### Buttons

- Enabled secondary buttons and navigation controls use a Lightest Gray (`#f2f2f2`) hover background with Near Black (`#212121`) labels and icons.
- The conversation navigation toggle stays transparent on hover and swaps its icon.

**Ghost / Transparent**
- Background: transparent (`rgba(255, 255, 255, 0)`)
- Text: Cohere Black (`#000000`)
- No border visible
- Focus: solid 2px outline in Interaction Blue
- The primary button style — invisible until interacted with

**Dark Solid**
- The default background is Deep Dark (`#17171c`).
- The enabled hover background is Dark Gray (`#333337`). Labels and icons stay Pure White (`#ffffff`) in both states.
- For CTA on light surfaces
- Pill-shaped or standard radius

**Outlined**
- Border-based containment
- Used in secondary actions

### Cards & Containers
- Background: Pure White (`#ffffff`)
- Border: thin solid Lightest Gray (`1px solid #f2f2f2`) for subtle cards; Cool Border (`#d9d9dd`) for emphasized
- Radius: **22px** — the signature Cohere radius for primary cards, images, and dialog containers. Also 4px, 8px, 16px, 20px for smaller elements
- Shadow: minimal — Cohere relies on background color and borders rather than shadows
- Special: `0px 0px 22px 22px` radius (bottom-only rounding) for section containers
- Dialog: 8px radius for modal/dialog boxes

### Inputs & Forms
- Text: white on dark input, black on light
- 文本输入框、下拉框和多行输入框聚焦时只显示一圈清晰的焦点线。使用 2px 实线 Interaction Blue，`outline-offset: -1px`，原有边框变为透明以保持尺寸。禁止叠加可见边框、外圈或阴影形成双线框。
- 已触发校验错误的字段聚焦时，同一圈焦点线使用 Error Red。键盘 Tab 导航时焦点线必须可见。

### Navigation
- Clean horizontal nav on white or dark background
- Logo: Cohere wordmark (custom SVG)
- Links: Dark text at the UI size in Unica77
- CTA: Dark solid button
- Mobile: hamburger collapse

### Image Treatment
- Enterprise photography with diverse subjects and environments
- Purple-tinted hero photography for dramatic sections
- Product UI screenshots on dark surfaces
- Images with 22px radius matching card system
- Full-bleed purple gradient sections

### Distinctive Components

**22px Card System**
- The 22px border-radius is Cohere's visual signature
- All primary cards, images, and containers use this radius
- Creates a cloud-like, organic softness that's distinctive from the typical 8–12px

**Enterprise Trust Bar**
- Company logos displayed in a horizontal strip
- Demonstrates enterprise adoption
- Clean, monochrome logo treatment

**Purple Hero Bands**
- Full-width deep purple sections housing product showcases
- Create dramatic visual breaks in the white page flow
- Product screenshots float within the purple environment

**Uppercase Code Tags**
- CohereMono in uppercase with letter-spacing
- Used as section markers and categorization labels
- Creates a technical, structured information hierarchy

## 5. Layout Principles

### Spacing System
- Base unit: 8px
- Scale: 2px, 6px, 8px, 10px, 12px, 16px, 20px, 22px, 24px, 28px, 32px, 36px, 40px, 56px, 60px
- Button padding varies by variant
- Card internal padding: approximately 24–32px
- Section vertical spacing: generous (56–60px between sections)

### Grid & Container
- Max container width: up to 2560px (very wide) with responsive scaling
- Hero: centered with dramatic typography
- Feature sections: multi-column card grids
- Enterprise sections: full-width purple bands
- 26 breakpoints detected — extremely granular responsive system

### Whitespace Philosophy
- **Enterprise clarity**: Each section presents one clear proposition with breathing room between.
- **Photography as hero**: Large photographic sections provide visual interest without requiring decorative design elements.
- **Card grouping**: Related content is grouped into 22px-rounded cards, creating natural information clusters.

### Border Radius Scale
- Sharp (4px) for other navigation controls, small tags, and pagination.
- Comfortable (8px) for workspace sidebar navigation links, dialog boxes, secondary containers, and small cards.
- Generous (16px): Featured containers, medium cards
- Large (20px): Large feature cards
- Signature (22px): Primary cards, hero images, main containers — THE Cohere radius
- Pill (9999px): Buttons, tags, status indicators

## 6. Depth & Elevation

| Level | Treatment | Use |
|-------|-----------|-----|
| Flat (Level 0) | No shadow, no border | Page background, text blocks |
| Bordered (Level 1) | `1px solid #f2f2f2` or `#d9d9dd` | Standard cards, list separators |
| Purple Band (Level 2) | Full-width dark purple background | Hero sections, feature showcases |

**Shadow Philosophy**: Cohere is nearly shadow-free. Depth is communicated through **background color contrast** (white cards on purple bands, white surface on snow), **border containment** (cool gray borders), and the dramatic **light-to-dark section alternation**. When elements need elevation, they achieve it through being white-on-dark rather than through shadow casting.

## 7. Do's and Don'ts

### Do
- Use 22px border-radius on all primary cards and containers — it's the visual signature
- Use CohereText at the title size for sign-in and password page headings
- Use Unica77 for all body and UI text at weight 400
- Keep the palette black-and-white with cool gray borders
- Use Interaction Blue (#1863dc) only for hover/focus interactive states
- Use deep purple sections for dramatic visual breaks and product showcases
- Apply uppercase + letter-spacing on CohereMono for section labels
- Maintain enterprise-appropriate photography with diverse subjects

### Don't
- Don't use border-radius other than 22px on primary cards — the signature radius matters
- Don't introduce warm colors — the palette is strictly cool-toned
- Don't use heavy shadows — depth comes from color contrast and borders
- Don't use bold (700+) weight on body text — 400–500 is the range
- Don't skip the serif/sans hierarchy — CohereText for headlines, Unica77 for body
- Don't use purple as a surface color for cards — purple is reserved for full-width sections
- Don't reduce section spacing below 40px — enterprise layouts need breathing room
- Don't use decoration on buttons by default — ghost/transparent is the base state

## 8. Responsive Behavior

### Breakpoints
| Name | Width | Key Changes |
|------|-------|-------------|
| Small Mobile | <425px | Compact layout, minimal spacing |
| Mobile | 425–640px | Single column, stacked cards |
| Large Mobile | 640–768px | Minor spacing adjustments |
| Tablet | 768–1024px | 2-column grids begin |
| Desktop | 1024–1440px | Full multi-column layout |
| Large Desktop | 1440–2560px | Maximum container width |

*26 breakpoints detected — one of the most granularly responsive sites in the dataset.*

### Touch Targets
- Buttons adequately sized for touch interaction
- Navigation links with comfortable spacing
- Card surfaces as touch targets

### Collapsing Strategy
- **Navigation**: Full nav collapses to hamburger
- **Feature grids**: Multi-column → 2-column → single column
- **Typography**: Use the shared size tokens at every breakpoint
- **Purple sections**: Maintain full-width, content stacks
- **Card grids**: 3 → 2 → 1 column

### Image Behavior
- Photography scales proportionally within 22px-radius containers
- Product screenshots maintain aspect ratio
- Purple sections scale background proportionally

## 9. Agent Prompt Guide

### Quick Color Reference
- Primary Text: "Cohere Black (#000000)"
- Page Background: "Pure White (#ffffff)"
- Secondary Text: "Near Black (#212121)"
- Dark Solid Button Hover — Dark Gray (`#333337`) with Pure White (`#ffffff`).
- Secondary Button and Navigation Hover — Lightest Gray (`#f2f2f2`) with Near Black (`#212121`).
- Focus Accent: "Interaction Blue (#1863dc)"
- Muted Text: "Muted Slate (#93939f)"
- Card Borders: "Lightest Gray (#f2f2f2)"
- Section Borders: "Border Cool (#d9d9dd)"

### Example Component Prompts
- "Set page titles at the title size and section headings at the body size with medium weight. Use the UI size for supporting labels and controls."

### Iteration Guide
1. Focus on ONE component at a time
2. Always use 22px radius for primary cards — "the Cohere card roundness"
3. Specify the typeface — CohereText for authentication titles, Unica77 for the workspace, CohereMono for technical labels
4. Use Dark Gray (`#333337`) for dark solid button hover and Lightest Gray (`#f2f2f2`) for secondary button and navigation hover. Use Interaction Blue (`#1863dc`) for keyboard focus and link accents.
5. Keep surfaces white with cool gray borders — no warm tones
6. Purple is for full-width sections, never card backgrounds

## iWork 品牌素材

横版标志使用 `docs/brand/iwork-lockup*.svg`，空间有限时使用独立图标 `iwork-icon*.svg`。浅底用炭黑版（`-black.svg`），深底用白色版（`-white.svg`）。无颜色后缀的 SVG 使用 `currentColor`，内联时继承文字颜色。[明暗背景预览](docs/brand/preview.png)
