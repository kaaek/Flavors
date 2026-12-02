import { Icon } from './Icon'
import { LOCALE } from '../lib/locale'

const day = new Intl.DateTimeFormat(LOCALE, { dateStyle: 'medium' })

/** FR-F9.2: the warnings on a profile, newest first. Shows nothing when there are none. */
export function WarningsCard({
  title,
  intro,
  warnings,
}: {
  title: string
  intro: string
  warnings: { createdAt: string; reason?: string }[]
}) {
  if (warnings.length === 0) return null
  return (
    <section className="fl-alert fl-alert--warning" aria-label={title}>
      <Icon name="alert" />
      <div>
        <b>{title}</b>
        {intro}
        <ul>
          {warnings.map((warning, index) => (
            <li key={`${warning.createdAt}-${index}`}>
              {day.format(new Date(warning.createdAt))}
              {warning.reason ? `: ${warning.reason}` : ''}
            </li>
          ))}
        </ul>
      </div>
    </section>
  )
}
