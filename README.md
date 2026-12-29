# Overview

This repository contains the updated implementation of the Chorus
system (version 0.1.3) for differential privacy, to accompany the
following paper:

- [**CHORUS: a Programming Framework for Building Scalable Differential
Privacy Mechanisms.**](https://conferences.computer.org/eurosp/pdfs/EuroSP2020-2psedXWK6U4prXdo7t91Gm/508700a535/508700a535.pdf) Noah Johnson, Joseph P. Near, Joseph
M. Hellerstein, Dawn Song. *EuroS&P 2020*.

This is an updated release of Chorus (version 0.1.3). The original
release of Chorus is available
[here](https://github.com/uber-archive/sql-differential-privacy); see
the original repository and the paper for more documentation.

## Building & Running

This framework is written in Scala and built using Maven. The code has been tested on Mac OS X and Linux. To build the code:

```
$ mvn package
```

## Running Examples

The file `examples/MechanismExamples.scala` contains several examples
from the paper. To run the examples, after building Chorus:

```
mvn exec:java -Dexec.mainClass="examples.MechanismExamples"
```

## Noise Scale for WPINQ Self Joins

This fork changes the noise scale of `WPINQRewriter`. The original code at
commit `35b9c06` adds Laplace noise of scale `1/ε`, however often a query uses
the same table. In a self join, one row takes part in both sides of the join,
so replacing it can change the result by more than 1. The noise then does not
cover a budget of `ε` for the whole query, which is how `DPRewriterConfig`
describes `epsilon`.

The example shows this on synthetic employees who are joined to their managers:

```
mvn test-compile exec:java -Dexec.classpathScope=test -Dexec.mainClass="examples.WPINQSelfJoinExample"
```

On JDK 21, add `-Dscala.version=2.12.18`.

For `ε = 1`, it prints these privacy losses between two tables that differ in
one row:

| Query | Change of the result | Loss at scale `1/ε` | Loss with this fork |
|---|---|---|---|
| Self join, one count | 1/2 + 50/51 = 1.480 | 1.480 | 0.740 (scale `2/ε`) |
| Self join, `GROUP BY` | 2 (1/2 + 50/51) = 2.961 | 2.961 | 0.740 (scale `4/ε`) |

**Neighboring databases.** Two databases are neighbors if one row of one table
is replaced by another, as in Section 2 of the Chorus paper. Tables marked
`isPublic` do not change. The noise also covers adding or removing one row. It
does not cover several rows that belong to the same person.

**New scale.** Let `k` be the largest number of times that the query uses any one
table that is not public.

| Query | Noise scale |
|---|---|
| One count over a table, or over a join without further filters or joins | `k/ε` |
| `GROUP BY`, or a filter or another join applied to the output of a join | `2k/ε` |

**Why.** By Theorem 4 of the [WPINQ paper](https://arxiv.org/abs/1203.3453), the
output of a join changes by at most the sum of the changes of its two inputs.
Adding or removing one row therefore changes the weights by at most 1 per use of
its table, or `k` in total.

- A replacement removes one row and adds another, so the weights change by at
  most `2k`. A histogram can come close to this, since the two rows can fall into
  different bins. In `WPINQSensitivityTest`, one replacement changes a self join
  by 200/51 = 3.92.
- For one count over a plain join, adding a row never lowers the result. The
  removed and the added row then have opposite effects, and `k` is enough.
- This fails if the join is filtered afterwards. A new row lowers the weights of
  the rows with the same key, and the filter may then drop the new row itself.
  One replacement can thus change the count by more than 1, even without a self
  join.

If a query uses several tables, only one of them changes, so `k` is their maximum
and not their sum. A different `initialWeights` counts with its value instead of 1.

The WPINQ paper keeps the noise at `1/ε` and instead charges `kε` for a table that
is used `k` times (Section 2.3). Callers who already do this should now pass the
total budget of the query as `epsilon`.

**Not covered.** The bound is derived for scans, projections, filters, equijoins
and `UNION ALL`. Other operators, such as `LIMIT` and `EXCEPT`, are still accepted
but have not been analyzed. As in the original code, a count without `GROUP BY`
returns `NULL` if no row matches, which reveals that the result is empty.

This change has not been reviewed by the maintainer of Chorus.

## Potential Security Issues

This repo contains a proof-of-concept implementation resulting from a
research project; we did not attempt to mitigate issues resulting from
floating-point arithmetic or side channels. In particular, the
following known attacks might be possible, depending on the deployment
scenario and DBMS you use:

- [On significance of the least significant bits for differential
  privacy](https://dl.acm.org/doi/pdf/10.1145/2382196.2382264). Ilya
  Mironov, CCS 2012.
- [Widespread Underestimation of Sensitivity in Differentially Private
  Libraries and How to Fix It](https://arxiv.org/abs/2207.10635).
  Casacuberta et al., preprint, July 2022.
- [Side-Channel Attacks on Query-Based Data
  Anonymization](https://dl.acm.org/doi/pdf/10.1145/3460120.3484751).
  Boenisch et al., CCS 2021.

Please don't use this code in production without considering these
issues first.

## License

This project is released under the MIT License.

## Contact Information

This code is maintained by [Joe Near](http://www.uvm.edu/~jnear/).
