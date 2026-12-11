<script>
  import { ArrowDownToLine, ArrowUpRight, CirclePlay, Download, RefreshCw, Tv } from 'lucide-svelte'

  import Reveal from '../components/Reveal.svelte'
  import SectionHeading from '../components/SectionHeading.svelte'
  import { android } from '../content.js'
  import { buttonClass } from '../lib/ui.js'

  const base = import.meta.env.BASE_URL.replace(/\/$/, '')
</script>

<section id="android" tabindex="-1" class="scroll-mt-20 bg-canvas px-4 py-24 outline-none sm:px-9 sm:py-28">
  <SectionHeading eyebrow={android.eyebrow} title={android.title} sub={android.sub} />
  <div class="mx-auto mt-14 grid max-w-[1120px] items-center gap-10 lg:grid-cols-[1.08fr_0.92fr] lg:gap-14">
    <Reveal class="min-w-0">
      <div class="overflow-hidden rounded-[10px] border-[2.5px] border-[#2a2f3d] bg-navy shadow-window">
        <img
          src="{base}/{android.screenshot}"
          alt={android.screenshotAlt}
          width="1920"
          height="1080"
          loading="lazy"
          class="block h-auto w-full"
        />
      </div>
      <p class="mt-4 text-center text-sm text-muted">
        OpenStream TV on Android TV. The same app runs on Fire TV, Google TV and phones.
      </p>
    </Reveal>

    <Reveal delay={0.08} class="min-w-0">
      <div class="rounded-sm border border-line bg-surface p-6 shadow-soft sm:p-7">
        <div class="flex flex-wrap items-center gap-3">
          <a href={android.primary.href} class={buttonClass('primary', 'md')} download>
            <ArrowDownToLine size={18} aria-hidden="true" />
            {android.primary.label}
          </a>
          <a href={android.secondary.href} class={buttonClass('outline', 'md')}>
            {android.secondary.label}
            <ArrowUpRight size={15} aria-hidden="true" />
          </a>
        </div>

        <a
          href={android.downloader.href}
          target="_blank"
          rel="noreferrer"
          class="mt-6 flex items-center gap-4 rounded-sm border border-line bg-canvas px-4 py-3.5 transition-colors hover:border-[#d6d9df]"
        >
          <Tv size={22} class="shrink-0 text-brand" aria-hidden="true" />
          <span class="min-w-0 flex-1">
            <span class="block text-xs font-semibold tracking-[0.08em] text-muted uppercase">{android.downloader.label}</span>
            <span class="block text-[15px] leading-6 text-body">{android.downloader.note}</span>
          </span>
          <span class="rounded-xs bg-navy px-3 py-1.5 font-mono text-lg font-bold tracking-[0.08em] text-white">{android.downloader.code}</span>
        </a>

        <ul class="mt-6 grid gap-4 sm:grid-cols-2">
          {#each android.points as point, i (point.title)}
            <li class="flex gap-3">
              <span class="mt-0.5 grid size-7 shrink-0 place-items-center rounded-sm bg-brand-soft text-brand">
                {#if i === 0}
                  <Tv size={15} aria-hidden="true" />
                {:else if i === 1}
                  <CirclePlay size={15} aria-hidden="true" />
                {:else if i === 2}
                  <Download size={15} aria-hidden="true" />
                {:else}
                  <RefreshCw size={15} aria-hidden="true" />
                {/if}
              </span>
              <span>
                <span class="block text-[15px] leading-6 font-bold text-ink">{point.title}</span>
                <span class="block text-sm leading-6 text-muted">{point.body}</span>
              </span>
            </li>
          {/each}
        </ul>
      </div>
    </Reveal>
  </div>
</section>
