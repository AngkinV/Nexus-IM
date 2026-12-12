import defaultTheme from 'tailwindcss/defaultTheme'

/** @type {import('tailwindcss').Config} */
export default {
  darkMode: 'class',
  content: ['./index.html', './src/**/*.{vue,js,ts,jsx,tsx}'],
  corePlugins: {
    // Element Plus ships its own reset; keep Tailwind's preflight off so the
    // two resets do not fight over form controls.
    preflight: false
  },
  theme: {
    extend: {
      colors: {
  "on-tertiary-fixed": "rgb(var(--prism-on-tertiary-fixed) / <alpha-value>)",
  "secondary": "rgb(var(--prism-secondary) / <alpha-value>)",
  "on-primary-fixed": "rgb(var(--prism-on-primary-fixed) / <alpha-value>)",
  "surface-container-high": "rgb(var(--prism-surface-container-high) / <alpha-value>)",
  "on-secondary-fixed": "rgb(var(--prism-on-secondary-fixed) / <alpha-value>)",
  "error": "rgb(var(--prism-error) / <alpha-value>)",
  "secondary-fixed-dim": "rgb(var(--prism-secondary-fixed-dim) / <alpha-value>)",
  "on-tertiary-fixed-variant": "rgb(var(--prism-on-tertiary-fixed-variant) / <alpha-value>)",
  "on-error": "rgb(var(--prism-on-error) / <alpha-value>)",
  "on-secondary-fixed-variant": "rgb(var(--prism-on-secondary-fixed-variant) / <alpha-value>)",
  "error-container": "rgb(var(--prism-error-container) / <alpha-value>)",
  "tertiary-container": "rgb(var(--prism-tertiary-container) / <alpha-value>)",
  "surface-container-low": "rgb(var(--prism-surface-container-low) / <alpha-value>)",
  "surface-container": "rgb(var(--prism-surface-container) / <alpha-value>)",
  "on-secondary": "rgb(var(--prism-on-secondary) / <alpha-value>)",
  "surface": "rgb(var(--prism-surface) / <alpha-value>)",
  "tertiary-fixed": "rgb(var(--prism-tertiary-fixed) / <alpha-value>)",
  "on-secondary-container": "rgb(var(--prism-on-secondary-container) / <alpha-value>)",
  "background": "rgb(var(--prism-background) / <alpha-value>)",
  "outline": "rgb(var(--prism-outline) / <alpha-value>)",
  "surface-bright": "rgb(var(--prism-surface-bright) / <alpha-value>)",
  "on-primary-fixed-variant": "rgb(var(--prism-on-primary-fixed-variant) / <alpha-value>)",
  "on-primary-container": "rgb(var(--prism-on-primary-container) / <alpha-value>)",
  "outline-variant": "rgb(var(--prism-outline-variant) / <alpha-value>)",
  "on-surface": "rgb(var(--prism-on-surface) / <alpha-value>)",
  "surface-dim": "rgb(var(--prism-surface-dim) / <alpha-value>)",
  "tertiary": "rgb(var(--prism-tertiary) / <alpha-value>)",
  "inverse-primary": "rgb(var(--prism-inverse-primary) / <alpha-value>)",
  "on-tertiary": "rgb(var(--prism-on-tertiary) / <alpha-value>)",
  "on-error-container": "rgb(var(--prism-on-error-container) / <alpha-value>)",
  "secondary-container": "rgb(var(--prism-secondary-container) / <alpha-value>)",
  "surface-container-highest": "rgb(var(--prism-surface-container-highest) / <alpha-value>)",
  "inverse-on-surface": "rgb(var(--prism-inverse-on-surface) / <alpha-value>)",
  "on-primary": "rgb(var(--prism-on-primary) / <alpha-value>)",
  "on-surface-variant": "rgb(var(--prism-on-surface-variant) / <alpha-value>)",
  "primary-container": "rgb(var(--prism-primary-container) / <alpha-value>)",
  "primary": "rgb(var(--prism-primary) / <alpha-value>)",
  "on-background": "rgb(var(--prism-on-background) / <alpha-value>)",
  "tertiary-fixed-dim": "rgb(var(--prism-tertiary-fixed-dim) / <alpha-value>)",
  "primary-fixed": "rgb(var(--prism-primary-fixed) / <alpha-value>)",
  "on-tertiary-container": "rgb(var(--prism-on-tertiary-container) / <alpha-value>)",
  "inverse-surface": "rgb(var(--prism-inverse-surface) / <alpha-value>)",
  "surface-variant": "rgb(var(--prism-surface-variant) / <alpha-value>)",
  "surface-container-lowest": "rgb(var(--prism-surface-container-lowest) / <alpha-value>)",
  "surface-tint": "rgb(var(--prism-surface-tint) / <alpha-value>)",
  "primary-fixed-dim": "rgb(var(--prism-primary-fixed-dim) / <alpha-value>)",
  "secondary-fixed": "rgb(var(--prism-secondary-fixed) / <alpha-value>)"
},
      borderRadius: {
  "DEFAULT": "0.25rem",
  "lg": "0.5rem",
  "xl": "0.75rem",
  "full": "9999px"
},
      spacing: {
  "space-sm": "0.5rem",
  "margin-desktop": "2rem",
  "space-md": "1rem",
  "gutter": "1rem",
  "space-xl": "2.5rem",
  "space-xs": "0.25rem",
  "gutter-desktop": "1.5rem",
  "margin": "1rem",
  "space-lg": "1.5rem"
},
      fontFamily: {
  "headline-lg-mobile": [
    "Geist Sans"
  ],
  "code": [
    "JetBrains Mono",
    "ui-monospace",
    "monospace"
  ],
  "display-lg-mobile": [
    "Geist Sans"
  ],
  "headline-lg": [
    "Geist Sans"
  ],
  "label-md": [
    "Geist Sans"
  ],
  "body-md": [
    "Geist Sans"
  ],
  "body-lg": [
    "Geist Sans"
  ],
  "display-lg": [
    "Geist Sans"
  ],
  "label-sm": [
    "Geist Sans"
  ],
  "headline-md": [
    "Geist Sans"
  ]
},
      fontSize: {
  "headline-lg-mobile": [
    "1.5rem",
    {
      "lineHeight": "2rem",
      "letterSpacing": "-0.015em",
      "fontWeight": "600"
    }
  ],
  "code": [
    "0.8125rem",
    {
      "lineHeight": "1.375rem",
      "letterSpacing": "0em",
      "fontWeight": "400"
    }
  ],
  "display-lg-mobile": [
    "2.25rem",
    {
      "lineHeight": "2.75rem",
      "letterSpacing": "-0.02em",
      "fontWeight": "600"
    }
  ],
  "headline-lg": [
    "2rem",
    {
      "lineHeight": "2.5rem",
      "letterSpacing": "-0.02em",
      "fontWeight": "600"
    }
  ],
  "label-md": [
    "0.8125rem",
    {
      "lineHeight": "1.125rem",
      "letterSpacing": "0.01em",
      "fontWeight": "500"
    }
  ],
  "body-md": [
    "0.875rem",
    {
      "lineHeight": "1.5rem",
      "letterSpacing": "0em",
      "fontWeight": "400"
    }
  ],
  "body-lg": [
    "1rem",
    {
      "lineHeight": "1.625rem",
      "letterSpacing": "-0.005em",
      "fontWeight": "400"
    }
  ],
  "display-lg": [
    "3rem",
    {
      "lineHeight": "3.5rem",
      "letterSpacing": "-0.03em",
      "fontWeight": "600"
    }
  ],
  "label-sm": [
    "0.75rem",
    {
      "lineHeight": "1rem",
      "letterSpacing": "0.02em",
      "fontWeight": "500"
    }
  ],
  "headline-md": [
    "1.25rem",
    {
      "lineHeight": "1.75rem",
      "letterSpacing": "-0.01em",
      "fontWeight": "500"
    }
  ]
}
    }
  },
  plugins: []
}
