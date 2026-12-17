import { memo } from 'react'
function ridge(layer: number) {
  let y = 0
  return Array.from({ length: 241 }, (_, i) => {
    const x = i * 3.1
    y = 0.66 * y + Math.sin((i + 17 * layer) * i * 15) * 3
    const h =
      385 +
      layer * 67 +
      80 * Math.sin(x * 0.006 + layer * 2.65) +
      24 * Math.sin(x * 0.016 + layer * 1.88) +
      11 * Math.sin(x * 0.037 + layer * 3) +
      y
    return x.toFixed(1) + ',' + h.toFixed(1)
  }).join(' ')
}
const palette = ['#a5beba', '#80a5a2', '#658e8d', '#4f7978', '#315e60', '#23494c']
export default memo(function Landscape() {
  return (
    <svg className="landscape" viewBox="0 0 740 960" preserveAspectRatio="xMidYMax slice" aria-hidden>
      <defs>
        <linearGradient id="sky" x2="0" y2="1">
          <stop stopColor="#c9dfd9" />
          <stop offset=".43" stopColor="#faefd7" />
          <stop offset="1" stopColor="#a3c7c0" />
        </linearGradient>
        <linearGradient id="mist" x2="0" y2="1">
          <stop stopColor="#f3e9ca" stopOpacity="0" />
          <stop offset="1" stopColor="#edf2dc" stopOpacity=".79" />
        </linearGradient>
        <filter id="paper">
          <feTurbulence type="fractalNoise" baseFrequency=".6" numOctaves="3" stitchTiles="stitch" />
        </filter>
        <path id="pine" d="M0 0l-3 13h2l-4 9h2l-5 10h3l-6 14H11l-6-14h3l-5-10h2l-4-9h2z" />
      </defs>
      <rect width="740" height="960" fill="url(#sky)" />
      <circle cx="493" cy="315" r="65" fill="#fff9dd" />
      {palette.map((color, i) => (
        <g key={color}>
          <polygon points={'0,960 ' + ridge(i) + ' 740,960'} fill={color} />
          <rect y={345 + i * 66} width="740" height="210" fill="url(#mist)" />
        </g>
      ))}
      <path d="M0 713Q520 725 740 711V960H0" fill="#85a9a3" />
      {Array.from({ length: 140 }, (_, i) => (
        <path
          key={i}
          stroke="#f6edd5"
          opacity=".45"
          d={'M' + ((i * 271) % 740) + ' ' + (720 + ((i * 137) % 217)) + 'h' + (i % 69)}
        />
      ))}
      {[0, 1].map((side) => (
        <g
          fill={side ? '#163f42' : '#295756'}
          key={side}
          transform={side ? 'translate(740 42) scale(-1 1)' : ''}
        >
          <path d="M0 725 Q210 805 462 850L580 960H0Z" />
          {Array.from({ length: 112 }, (_, i) => {
            const x = i * 4
            const scale = (0.3 + Math.sin(2317 * i * i) ** 2 * 2.5) * (1 - x / 530)
            return (
              <use
                href="#pine"
                key={i}
                transform={
                  'translate(' + x + ' ' + (725 + x * 0.26 - 32 * scale) + ') scale(' + scale + ')'
                }
              />
            )
          })}
        </g>
      ))}
      <path
        transform="translate(37 30)"
        fill="none"
        stroke="#305657"
        strokeWidth="2"
        d="M339 286q9-1 14 5q3-8 13-8m20-25q7 0 10 5q3-7 9-6m-115 44q6-1 10 4q2-5 8-6"
      />
      <rect
        width="740"
        height="960"
        filter="url(#paper)"
        opacity=".135"
        style={{ mixBlendMode: 'multiply' }}
      />
    </svg>
  )
})
