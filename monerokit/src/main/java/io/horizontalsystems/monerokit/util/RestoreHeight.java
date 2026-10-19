/*
 * Copyright (c) 2018 m2049r
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package io.horizontalsystems.monerokit.util;

import java.text.ParseException;
import java.text.SimpleDateFormat;
import java.util.Calendar;
import java.util.Collections;
import java.util.Date;
import java.util.GregorianCalendar;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.TimeZone;
import java.util.concurrent.TimeUnit;

public class RestoreHeight {
    static final int DIFFICULTY_TARGET = 120; // seconds

    static private volatile RestoreHeight Singleton = null;

    static public RestoreHeight getInstance() {
        if (Singleton == null) {
            synchronized (RestoreHeight.class) {
                if (Singleton == null) {
                    Singleton = new RestoreHeight();
                }
            }
        }
        return Singleton;
    }

    private final Map<String, Long> blockheight = new HashMap<>();

     private RestoreHeight() {
        blockheight.put("2014-05-01", 18844L);
        blockheight.put("2014-06-01", 65406L);
        blockheight.put("2014-07-01", 108882L);
        blockheight.put("2014-08-01", 153594L);
        blockheight.put("2014-09-01", 198072L);
        blockheight.put("2014-10-01", 241088L);
        blockheight.put("2014-11-01", 285305L);
        blockheight.put("2014-12-01", 328069L);
        blockheight.put("2015-01-01", 372369L);
        blockheight.put("2015-02-01", 416505L);
        blockheight.put("2015-03-01", 456631L);
        blockheight.put("2015-04-01", 501084L);
        blockheight.put("2015-05-01", 543973L);
        blockheight.put("2015-06-01", 588326L);
        blockheight.put("2015-07-01", 631187L);
        blockheight.put("2015-08-01", 675484L);
        blockheight.put("2015-09-01", 719725L);
        blockheight.put("2015-10-01", 762463L);
        blockheight.put("2015-11-01", 806528L);
        blockheight.put("2015-12-01", 849041L);
        blockheight.put("2016-01-01", 892866L);
        blockheight.put("2016-02-01", 936736L);
        blockheight.put("2016-03-01", 977691L);
        blockheight.put("2016-04-01", 1015848L);
        blockheight.put("2016-05-01", 1037417L);
        blockheight.put("2016-06-01", 1059651L);
        blockheight.put("2016-07-01", 1081269L);
        blockheight.put("2016-08-01", 1103630L);
        blockheight.put("2016-09-01", 1125983L);
        blockheight.put("2016-10-01", 1147617L);
        blockheight.put("2016-11-01", 1169779L);
        blockheight.put("2016-12-01", 1191402L);
        blockheight.put("2017-01-01", 1213861L);
        blockheight.put("2017-02-01", 1236197L);
        blockheight.put("2017-03-01", 1256358L);
        blockheight.put("2017-04-01", 1278622L);
        blockheight.put("2017-05-01", 1300239L);
        blockheight.put("2017-06-01", 1322564L);
        blockheight.put("2017-07-01", 1344225L);
        blockheight.put("2017-08-01", 1366664L);
        blockheight.put("2017-09-01", 1389113L);
        blockheight.put("2017-10-01", 1410738L);
        blockheight.put("2017-11-01", 1433039L);
        blockheight.put("2017-12-01", 1454639L);
        blockheight.put("2018-01-01", 1477201L);
        blockheight.put("2018-02-01", 1499599L);
        blockheight.put("2018-03-01", 1519796L);
        blockheight.put("2018-04-01", 1542067L);
        blockheight.put("2018-05-01", 1562861L);
        blockheight.put("2018-06-01", 1585135L);
        blockheight.put("2018-07-01", 1606715L);
        blockheight.put("2018-08-01", 1629017L);
        blockheight.put("2018-09-01", 1651347L);
        blockheight.put("2018-10-01", 1673031L);
        blockheight.put("2018-11-01", 1695128L);
        blockheight.put("2018-12-01", 1716687L);
        blockheight.put("2019-01-01", 1738923L);
        blockheight.put("2019-02-01", 1761435L);
        blockheight.put("2019-03-01", 1781681L);
        blockheight.put("2019-04-01", 1803081L);
        blockheight.put("2019-05-01", 1824671L);
        blockheight.put("2019-06-01", 1847005L);
        blockheight.put("2019-07-01", 1868590L);
        blockheight.put("2019-08-01", 1890878L);
        blockheight.put("2019-09-01", 1913201L);
        blockheight.put("2019-10-01", 1934732L);
        blockheight.put("2019-11-01", 1957051L);
        blockheight.put("2019-12-01", 1978433L);
        blockheight.put("2020-01-01", 2001315L);
        blockheight.put("2020-02-01", 2023656L);
        blockheight.put("2020-03-01", 2044552L);
        blockheight.put("2020-04-01", 2066806L);
        blockheight.put("2020-05-01", 2088411L);
        blockheight.put("2020-06-01", 2110702L);
        blockheight.put("2020-07-01", 2132318L);
        blockheight.put("2020-08-01", 2154590L);
        blockheight.put("2020-09-01", 2176790L);
        blockheight.put("2020-10-01", 2198370L);
        blockheight.put("2020-11-01", 2220670L);
        blockheight.put("2020-12-01", 2242241L);
        blockheight.put("2021-01-01", 2264584L);
        blockheight.put("2021-02-01", 2286892L);
        blockheight.put("2021-03-01", 2307079L);
        blockheight.put("2021-04-01", 2329385L);
        blockheight.put("2021-05-01", 2351004L);
        blockheight.put("2021-06-01", 2373306L);
        blockheight.put("2021-07-01", 2394882L);
        blockheight.put("2021-08-01", 2417162L);
        blockheight.put("2021-09-01", 2439490L);
        blockheight.put("2021-10-01", 2461020L);
        blockheight.put("2021-11-01", 2483377L);
        blockheight.put("2021-12-01", 2504932L);
        blockheight.put("2022-01-01", 2527316L);
        blockheight.put("2022-02-01", 2549605L);
        blockheight.put("2022-03-01", 2569711L);
        blockheight.put("2022-04-01", 2591995L);
        blockheight.put("2022-05-01", 2613603L);
        blockheight.put("2022-06-01", 2635840L);
        blockheight.put("2022-07-01", 2657395L);
        blockheight.put("2022-08-01", 2679705L);
        blockheight.put("2022-09-01", 2701991L);
        blockheight.put("2022-10-01", 2723607L);
        blockheight.put("2022-11-01", 2745899L);
        blockheight.put("2022-12-01", 2767427L);
        blockheight.put("2023-01-01", 2789763L);
        blockheight.put("2023-02-01", 2811996L);
        blockheight.put("2023-03-01", 2832118L);
        blockheight.put("2023-04-01", 2854365L);
        blockheight.put("2023-05-01", 2875972L);
        blockheight.put("2023-06-01", 2898270L);
        blockheight.put("2023-07-01", 2919840L);
        blockheight.put("2023-08-01", 2942140L);
        blockheight.put("2023-09-01", 2964430L);
        blockheight.put("2023-10-01", 2986010L);
        blockheight.put("2023-11-01", 3008300L);
        blockheight.put("2023-12-01", 3029880L);
        blockheight.put("2024-01-01", 3052170L);
        blockheight.put("2024-02-01", 3074470L);
        blockheight.put("2024-03-01", 3095330L);
        blockheight.put("2024-04-01", 3117620L);
        blockheight.put("2024-05-01", 3139200L);
        blockheight.put("2024-06-01", 3161490L);
        blockheight.put("2024-07-01", 3183070L);
        blockheight.put("2024-08-01", 3205360L);
        blockheight.put("2024-09-01", 3227660L);
        blockheight.put("2024-10-01", 3249240L);
        blockheight.put("2024-11-01", 3271530L);
        blockheight.put("2024-12-01", 3293110L);
        blockheight.put("2025-01-01", 3315400L);
        blockheight.put("2025-02-01", 3337700L);
        blockheight.put("2025-03-01", 3357830L);
        blockheight.put("2025-04-01", 3380130L);
        blockheight.put("2025-05-01", 3401700L);
        blockheight.put("2025-06-01", 3424000L);
        blockheight.put("2025-07-01", 3445580L);
        blockheight.put("2025-08-01", 3467870L);
        blockheight.put("2025-09-01", 3490175L);
        blockheight.put("2025-10-01", 3511760L);
        blockheight.put("2025-11-01", 3534050L);
        blockheight.put("2025-12-01", 3555620L);
        blockheight.put("2026-01-01", 3577910L);
        blockheight.put("2026-02-01", 3600200L);
    }

    private static final TimeZone UTC = TimeZone.getTimeZone("UTC");

    /**
     * A Gregorian calendar in UTC. The table keys are Gregorian dates: a calendar from the
     * device locale (Buddhist in th-TH, Japanese in ja-JP-u-ca-japanese) gives other years.
     */
    private static Calendar utcCalendar() {
        return new GregorianCalendar(UTC, Locale.ROOT);
    }

    /**
     * yyyy-MM-dd on a Gregorian UTC calendar with ASCII digits. A formatter in the device
     * locale writes Persian, Arabic, Bengali (and other) digits that match no table key.
     */
    public static SimpleDateFormat dayFormat(String pattern) {
        SimpleDateFormat format = new SimpleDateFormat(pattern, Locale.ROOT);
        format.setCalendar(utcCalendar());
        format.setLenient(false);
        return format;
    }

    public long getHeight(String date) {
        SimpleDateFormat parser = dayFormat("yyyy-MM-dd");
        try {
            return getHeight(parser.parse(date));
        } catch (ParseException ex) {
            throw new IllegalArgumentException(ex);
        }
    }

    /**
     * The height a brand new wallet starts its scan at. Never 0: a new wallet has no history,
     * and 0 scans the whole chain. A clock set before the newest table date gets that date's
     * height, which is still before the wallet was made.
     */
    public long getHeightForNewWallet(final Date now) {
        return Math.max(getHeight(now), Collections.max(blockheight.values()));
    }

    public long getHeight(final Date date) {
        Calendar cal = utcCalendar();
        cal.set(Calendar.DST_OFFSET, 0);
        cal.setTime(date);
        cal.add(Calendar.DAY_OF_MONTH, -2); // give it some leeway
        if (cal.get(Calendar.YEAR) < 2014)
            return 0;
        if ((cal.get(Calendar.YEAR) == 2014) && (cal.get(Calendar.MONTH) <= 3))
            // before May 2014
            return 0;

        Calendar query = (Calendar) cal.clone();

        SimpleDateFormat formatter = dayFormat("yyyy-MM-dd");

        String queryDate = formatter.format(date);

        cal.set(Calendar.DAY_OF_MONTH, 1);
        long prevTime = cal.getTimeInMillis();
        String prevDate = formatter.format(prevTime);
        // lookup blockheight at first of the month
        Long prevBc = blockheight.get(prevDate);
        if (prevBc == null) {
            // if too recent, go back in time and find latest one we have
            while (prevBc == null) {
                cal.add(Calendar.MONTH, -1);
                if (cal.get(Calendar.YEAR) < 2014) {
                    // No table date found. 0 is never after the true height, so a restore
                    // misses no funds; getHeightForNewWallet keeps a new wallet off 0.
                    return 0;
                }
                prevTime = cal.getTimeInMillis();
                prevDate = formatter.format(prevTime);
                prevBc = blockheight.get(prevDate);
            }
        }
        long height = prevBc;
        // now we have a blockheight & a date ON or BEFORE the restore date requested
        if (queryDate.equals(prevDate)) return height;
        // see if we have a blockheight after this date
        cal.add(Calendar.MONTH, 1);
        long nextTime = cal.getTimeInMillis();
        String nextDate = formatter.format(nextTime);
        Long nextBc = blockheight.get(nextDate);
        if (nextBc != null) { // we have a range - interpolate the blockheight we are looking for
            long diff = nextBc - prevBc;
            long diffDays = TimeUnit.DAYS.convert(nextTime - prevTime, TimeUnit.MILLISECONDS);
            long days = TimeUnit.DAYS.convert(query.getTimeInMillis() - prevTime,
                    TimeUnit.MILLISECONDS);
            height = Math.round(prevBc + diff * (1.0 * days / diffDays));
        } else {
            long days = TimeUnit.DAYS.convert(query.getTimeInMillis() - prevTime,
                    TimeUnit.MILLISECONDS);
            height = Math.round(prevBc + 1.0 * days * (24f * 60 * 60 / DIFFICULTY_TARGET));
        }
        return height;
    }
}
