/*
 * Copyright (c) 2017 Uber Technologies, Inc.
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy
 * of this software and associated documentation files (the "Software"), to deal
 * in the Software without restriction, including without limitation the rights
 * to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
 * copies of the Software, and to permit persons to whom the Software is
 * furnished to do so, subject to the following conditions:
 *
 * The above copyright notice and this permission notice shall be included in
 * all copies or substantial portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 * IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
 * FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
 * AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
 * LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 * OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN
 * THE SOFTWARE.
 */

package chorus.rewriting.differential_privacy

import chorus.analysis.histogram.{HistogramAnalysis, QueryType}
import chorus.dataflow.AggFunctions.COUNT
import chorus.dataflow.domain.UnitDomain
import chorus.exception.UnsupportedQueryException
import chorus.rewriting.rules.ColumnDefinition._
import chorus.rewriting.rules.Expr.{col, _}
import chorus.rewriting.rules.Operations._
import chorus.rewriting.rules._
import chorus.rewriting.{DPRewriterConfig, DPUtil, Rewriter}
import chorus.schema.{Database, Schema}
import chorus.sql.relational_algebra.{RelOrExpr, RelUtils, Relation}
import org.apache.calcite.rel.core._

import scala.collection.JavaConverters._

/**
  * Rewriter for WPINQ. Converts a SQL counting query into a query that returns a noisy count of weights.
  *
  * The Laplace noise has scale [[sensitivity]] / epsilon, so epsilon covers the whole query, including every use of the
  * same table. Two databases are neighbors if they differ in one row of one table that is not marked `isPublic`, and
  * the row is replaced, so all table sizes stay the same. The same noise also covers adding or removing one row.
  *
  * @see [[https://arxiv.org/abs/1203.3453 Calibrating Data to Sensitivity in Private Data Analysis]]
  */
class WPINQRewriter(config: WPINQConfig) extends Rewriter(config) {
  /** Bounds how far the weighted counts can move, summed over all histogram bins, when one row is replaced.
    *
    * The WPINQ join is stable: ||Join(A, B) - Join(A', B')|| <= ||A - A'|| + ||B - B'||. Adding or removing a row thus
    * moves the weights by at most the row's initial weight for each scan of its table. A replacement does both, so the
    * bound is twice the summed initial weights. Only one table changes, so different tables contribute their maximum.
    *
    * The factor of two is not needed if there is a single total and adding a row can never lower it: the removed and
    * the added row then move the total in opposite directions.
    *
    * The bound holds for scans, projections, filters, equijoins and UNION ALL. It is never below 1.
    */
  def sensitivity(root: Relation): Double = {
    val scans = root.collect { case Relation(t: TableScan) => t }.toList
    val privateScans = scans.filterNot { t =>
      Schema.getTableProperties(config.database, RelUtils.getQualifiedTableName(t)).get("isPublic").exists(_.toBoolean)
    }
    val weightPerTable = privateScans.groupBy(RelUtils.getQualifiedTableName).values.map { _.map(config.initialWeights).sum }

    val replacementFactor = if (isSingleTotal(root) && !changesJoinOutput(root)) 1.0 else 2.0
    math.max(1.0, replacementFactor * weightPerTable.foldLeft(0.0)(math.max))
  }

  /** True if no aggregation has grouped columns. */
  private def isSingleTotal(root: Relation): Boolean =
    root.collect { case Relation(a: Aggregate) => a }.forall(_.getGroupCount == 0)

  /** True if any operator other than a projection or the final count is applied to the output of a join. A new row
    * raises the join's total weight but lowers the weight of existing rows with the same key. If, for example, a filter
    * then drops the new row, the total falls.
    */
  private def changesJoinOutput(root: Relation): Boolean = {
    def readsJoin(node: RelOrExpr) = node.exists { case Relation(_: Join) => true; case _ => false }

    root.exists {
      case Relation(_: Project | _: Aggregate) => false
      case Relation(node) => node.getInputs.asScala.exists(input => readsJoin(Relation(input)))
      case _ => false
    }
  }

  def rewrite(root: Relation): Relation = {
    // Reject unsupported queries
    val histogramResults = new HistogramAnalysis().runAll(root, config.database)
    val queryType = QueryType.getQueryType(histogramResults(root))

    val isValidQueryType =
      Set(QueryType.HISTOGRAM, QueryType.NON_HISTOGRAM_STATISTICAL).contains(queryType) &&
        histogramResults(root).colFacts.filter(_.isAggregation).forall(_.outermostAggregation.contains(COUNT))

    if (!isValidQueryType) throw new UnsupportedQueryException("This rewriter only works on counting queries")

    val joinNodes = root.collect{ case Relation(j: Join) => j }
    if (joinNodes.exists{ join => RelUtils.extractEquiJoinColumns(join, join.getCondition).isEmpty })
      throw new UnsupportedQueryException("This rewriter only works on queries with equijoins")

    val laplaceNoiseScale = sensitivity(root) / config.epsilon

    root.rewriteRecursive(UnitDomain) { (node, orig, _) =>
      node match {
        // Add initial weight column to tables.
        case Relation(tbl: TableScan) => (node.project(*, (config.initialWeights(tbl): ValueExpr) AS "_weight"), ())

        // Ensure the weight column is projected through project nodes.
        case Relation(p: Project) => (p.reproject(*, col("_weight")), ())

        case Relation(j: Join) =>
          val (leftJoinCol, rightJoinCol) = RelUtils.extractEquiJoinColumns(j, j.getCondition).getOrElse(throw new UnsupportedQueryException("This rewriter only supports equijoin conditions."))

          val A = Relation(j.getLeft).rename(col("_weight") AS "_A_w").asAlias("_A")
          val B = Relation(j.getRight).rename(col("_weight") AS "_B_w").asAlias("_B")

          val Ak = A.agg (col(leftJoinCol)) (Sum(col("_A_w")) AS "_A_s")
          val Bk = B.agg (col(rightJoinCol)) (Sum(col("_B_w")) AS "_B_s")

          val newNode = node
            .replaceInputs(_ => List(A, B))
            .join(Ak, left(leftJoinCol) == right(0))
            .join(Bk, left(leftJoinCol) == right(0))
            .project(*, ((col("_A_w") * col("_B_w")) / (col("_A_s") + col("_B_s"))) AS "_weight")
            .remove(col("_A_w"), col("_B_w"), col("_A_s"), col("_B_s"))

          (newNode, ())

        case Relation(a: Aggregate) =>
          val groupedCols = RelUtils.getGroupedCols(a)
          val origColName = a.getRowType.getFieldNames.get(groupedCols.length)
          val weightSumRelation = Relation(a.getInput).agg (groupedCols: _*) (Sum(col("_weight")) AS "_weight_sum")

          // For histogram queries, ensure all values from domain appear in result set, assigning weighted sum 0 to
          // absent bins.
          val withFilledBins = DPUtil.addBinsFromDomain(weightSumRelation.unwrap.asInstanceOf[Aggregate], histogramResults(orig).colFacts, config)

          // Add noise to weights
          val result = withFilledBins
            .project(*, col("_weight_sum") + laplaceNoiseScale * DPUtil.LaplaceSample AS origColName)
            .remove(col("_weight_sum"))

          (result, ())

        case _ => (node, ())
      }
    }
  }
}

class WPINQConfig(
    override val epsilon: Double,
    override val database: Database,
    override val fillMissingBins: Boolean = true)
  extends DPRewriterConfig(epsilon, database, fillMissingBins) {
  /** The initial weight assigned to each record in the given table. Default is 1.0. */
  def initialWeights(table: TableScan): Double = 1.0
}
