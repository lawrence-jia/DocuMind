/** @type {import('tailwindcss').Config} */
module.exports = {
  darkMode: ["class"],
  content: ["./index.html", "./src/**/*.{ts,tsx}"],
  theme: {
    extend: {
      colors: {
        brand: {
          50: "#f1f5ef", 100: "#e4ede3", 200: "#c4d5c6", 300: "#a1bba6",
          400: "#739586", 500: "#4d7a65", 600: "#3f6c59", 700: "#356052",
          800: "#294d41", 900: "#244236", 950: "#172e25"
        },
        slate: {
          50: "#f7f7f3", 100: "#f0f0ea", 200: "#e3e4dd", 300: "#d0d3c7",
          400: "#85897e", 500: "#74776c", 600: "#5d6257", 700: "#51554d",
          800: "#363a32", 900: "#262824", 950: "#1d201a"
        },
        gray: {
          50: "#f7f7f3", 100: "#f0f0ea", 200: "#e3e4dd", 300: "#d0d3c7",
          400: "#85897e", 500: "#74776c", 600: "#5d6257", 700: "#51554d",
          800: "#363a32", 900: "#262824", 950: "#1d201a"
        },
        background: "hsl(var(--background))",
        foreground: "hsl(var(--foreground))",
        card: "hsl(var(--card))",
        "card-foreground": "hsl(var(--card-foreground))",
        popover: "hsl(var(--popover))",
        "popover-foreground": "hsl(var(--popover-foreground))",
        primary: "hsl(var(--primary))",
        "primary-foreground": "hsl(var(--primary-foreground))",
        secondary: "hsl(var(--secondary))",
        "secondary-foreground": "hsl(var(--secondary-foreground))",
        muted: "hsl(var(--muted))",
        "muted-foreground": "hsl(var(--muted-foreground))",
        accent: "hsl(var(--accent))",
        "accent-foreground": "hsl(var(--accent-foreground))",
        destructive: "hsl(var(--destructive))",
        "destructive-foreground": "hsl(var(--destructive-foreground))",
        border: "hsl(var(--border))",
        input: "hsl(var(--input))",
        ring: "hsl(var(--ring))",
        "chat-user": "hsl(var(--chat-user))",
        "chat-assistant": "hsl(var(--chat-assistant))"
      },
      fontFamily: {
        display: ["Georgia", "'Songti SC'", "STSong", "SimSun", "serif"],
        body: ["'Avenir Next'", "'Segoe UI'", "'PingFang SC'", "'Hiragino Sans GB'", "'Microsoft YaHei'", "sans-serif"],
        mono: ["SFMono-Regular", "Consolas", "'Liberation Mono'", "monospace"]
      },
      boxShadow: {
        soft: "0 16px 48px -12px rgb(38 40 36 / 12%)",
        glow: "0 0 0 3px rgb(53 96 82 / 8%)",
        neon: "0 2px 8px rgb(38 40 36 / 4%)"
      },
      keyframes: {
        "fade-up": {
          "0%": { opacity: 0, transform: "translateY(10px)" },
          "100%": { opacity: 1, transform: "translateY(0)" }
        },
        "pulse-soft": {
          "0%, 100%": { opacity: 1 },
          "50%": { opacity: 0.5 }
        },
        "blink": {
          "0%, 100%": { opacity: 1 },
          "50%": { opacity: 0 }
        },
        "spin-slow": {
          "0%": { transform: "rotate(0deg)" },
          "100%": { transform: "rotate(360deg)" }
        },
        "glow": {
          "0%, 100%": { opacity: 0.5 },
          "50%": { opacity: 1 }
        },
        "float": {
          "0%, 100%": { transform: "translateY(0)" },
          "50%": { transform: "translateY(-6px)" }
        }
      },
      animation: {
        "fade-up": "fade-up 0.35s ease-out",
        "pulse-soft": "pulse-soft 1.4s ease-in-out infinite",
        "blink": "blink 1s step-end infinite",
        "spin-slow": "spin-slow 4s linear infinite",
        "glow": "glow 2.6s ease-in-out infinite",
        "float": "float 6s ease-in-out infinite"
      },
      backgroundImage: {
        "gradient-radial": "radial-gradient(var(--tw-gradient-stops))",
        "grid-pattern":
          "linear-gradient(rgba(255,255,255,0.06) 1px, transparent 1px), linear-gradient(90deg, rgba(255,255,255,0.06) 1px, transparent 1px)"
      }
    }
  },
  plugins: [require("@tailwindcss/typography")]
};
