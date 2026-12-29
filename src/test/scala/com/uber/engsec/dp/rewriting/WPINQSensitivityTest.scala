package chorus.rewriting

import java.sql.{Connection, DriverManager}

import chorus.rewriting.differential_privacy.{WPINQConfig, WPINQRewriter}
import chorus.schema.Schema
import chorus.sql.QueryParser
import junit.framework.TestCase

import scala.util.Random

/** Runs rewritten queries on an in-memory H2 database, before and after one row is replaced, and checks that the weighted
  * counts move by at most the sensitivity used for the noise scale.
  *
  * All data is synthetic. H2 accepts the emitted SQL in PostgreSQL mode.
  */
class WPINQSensitivityTest extends TestCase {
  /** A row (id, manager_id, department) of table employees. */
  type Row = (Int, Int, Int)

  val database = Schema.getDatabase("test")
  var connection: Connection = _

  override def setUp(): Unit = {
    connection = DriverManager.getConnection("jdbc:h2:mem:;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE")
    execute("CREATE SCHEMA IF NOT EXISTS public")
    execute("CREATE TABLE public.employees(id INT, manager_id INT, department INT)")
    execute("CREATE TABLE public.departments(department_id INT)")
    execute("INSERT INTO public.departments VALUES (1), (2), (3), (4)")
    execute("CREATE TABLE public.recommendations(customer_id INT, product_id INT)")
  }

  override def tearDown(): Unit = connection.close()

  def execute(sql: String): Unit = {
    val statement = connection.createStatement()
    try statement.execute(sql) finally statement.close()
  }

  def load(rows: Seq[Row]): Unit = {
    execute("DELETE FROM public.employees")
    execute("INSERT INTO public.employees VALUES " + rows.mkString(", "))
  }

  /** Returns the weighted counts by bin. An infinite epsilon sets the noise scale to zero. Without grouping, the SQL sum
    * over an empty input is NULL, which is read as zero here.
    */
  def weightedCounts(query: String, isHistogram: Boolean): Map[Int, Double] = {
    val config = new WPINQConfig(Double.PositiveInfinity, database, fillMissingBins = isHistogram)
    val results = connection.createStatement().executeQuery(new WPINQRewriter(config).run(query).toSql())
    var counts = Map.empty[Int, Double]
    while (results.next())
      counts += (if (isHistogram) results.getInt(1) -> results.getDouble(2) else 0 -> results.getDouble(1))
    results.getStatement.close()
    counts
  }

  /** Returns the total change over all bins when the first row is replaced. */
  def change(query: String, before: Row, after: Row, others: Seq[Row]): Double = {
    val isHistogram = query.contains("GROUP BY")
    val Seq(x, y) = Seq(before, after).map { row => load(row +: others); weightedCounts(query, isHistogram) }
    TestCase.assertEquals(query, if (isHistogram) Set(1, 2, 3, 4) else Set(0), x.keySet ++ y.keySet)
    x.keySet.toSeq.map { bin => math.abs(x(bin) - y(bin)) }.sum
  }

  def sensitivity(query: String): Double =
    new WPINQRewriter(new WPINQConfig(1.0, database)).sensitivity(QueryParser.parseToRelTree(query, database))

  val selfJoin = "employees a JOIN employees b ON a.manager_id = b.id"
  val count = s"SELECT COUNT(*) FROM $selfJoin"
  val histogram = s"SELECT a.department, COUNT(*) FROM $selfJoin GROUP BY a.department"

  /** The replaced employee has one manager and 50 reports. */
  def testSelfJoinCount() = {
    val others = Seq((2, 0, 1), (3, 4, 1), (4, 0, 1)) ++ (101 to 150).map((_, 1, 1))
    val result = change(count, (99, 0, 1), (1, 2, 1), others)

    TestCase.assertEquals(1.0 / 2 + 50.0 / 51, result, 1e-9)
    TestCase.assertTrue(result > 1 && result <= sensitivity(count))
  }

  /** Both uses of the old row and both uses of the new row change a different bin, so the change is close to 4. */
  def testSelfJoinHistogram() = {
    // Each of the four keys matches 50 other rows. The keys 0 and 9 match nothing.
    val others = Seq.fill(50)(Seq((2, 0, 1), (9, 1, 2), (4, 0, 1), (9, 3, 4))).flatten
    val result = change(histogram, (1, 2, 1), (3, 4, 3), others)

    TestCase.assertEquals(4 * 50.0 / 51, result, 1e-9)
    TestCase.assertTrue(result > 2 && result <= sensitivity(histogram))
  }

  def testHistogramWithoutJoin() = {
    val query = "SELECT department, COUNT(*) FROM employees GROUP BY department"
    val result = change(query, (1, 0, 1), (1, 0, 2), Seq((2, 0, 1), (3, 0, 2)))

    TestCase.assertEquals(2.0, result, 1e-9)
    TestCase.assertEquals(2.0, sensitivity(query), 1e-9)
  }

  /** The table is used once, but the filter drops the old row after it has lowered the weights of 50 others. */
  def testFilteredJoin() = {
    val query =
      """SELECT COUNT(*) FROM employees JOIN recommendations ON employees.id = recommendations.customer_id
         WHERE employees.department = 1"""
    execute("INSERT INTO public.recommendations VALUES " + Seq.fill(50)("(1, 0), (2, 0)").mkString(", "))
    val result = change(query, (1, 0, 2), (2, 0, 1), Seq.fill(50)((1, 0, 1)))

    TestCase.assertEquals(50.0 / 51 + 25.0 / 101, result, 1e-9)
    TestCase.assertTrue(result > 1 && result <= sensitivity(query))
  }

  /** Queries with two joins are left out because H2 rejects the nested WITH clauses that they are rewritten to. */
  def testRandomReplacements() = {
    val queries = List(
      count,
      histogram,
      s"SELECT b.department, COUNT(*) FROM $selfJoin GROUP BY b.department",
      s"$count WHERE a.department = 1",
      """SELECT COUNT(*) FROM (SELECT id FROM employees WHERE department = 1
         UNION ALL SELECT manager_id FROM employees) t"""
    )
    val random = new Random(1)
    def row(): Row = (random.nextInt(3), random.nextInt(3), 1 + random.nextInt(4))

    for (_ <- 1 to 100) {
      val (before, after, others) = (row(), row(), Seq.fill(1 + random.nextInt(12))(row()))
      queries.foreach { query =>
        val result = change(query, before, after, others)
        TestCase.assertTrue(s"$query changed by $result", result <= sensitivity(query) + 1e-9)
      }
    }
  }
}
